import assert from "node:assert/strict";
import { IdentityFixture } from "./iam-fixtures.mjs";

// 只使用本轮前缀创建的人员和组织，不改动已有分配。
assert.match(
  process.env.DATAOCEAN_ACCEPTANCE_URL ?? "",
  /^http:\/\/127\.0\.0\.1:\d+$/,
);
const fixture = await new IdentityFixture().start();
const { admin, prefix } = fixture;
const alpha = await fixture.department("source");
const beta = await fixture.department("destination");
const child = await fixture.department("branch", alpha.id);
const role = await fixture.role("viewer", ["users.view"]);
const member = await fixture.user("member", alpha, [role]);
const assistant = await fixture.user("helper", beta);
const dept = (id) => admin.ok("/iam/departments/" + id);
const members = (id) =>
  admin.ok("/iam/departments/" + id + "/members?includeDescendants=false");
const user = (id) => admin.ok("/iam/users/" + id);
const target = async (id) => ({ id, version: (await dept(id)).version });

/**
 * 按当前部门版本核对；移出成员时关系编号还要绑定到路径。
 */
async function change(id, action, path, proposal) {
  const row = await dept(id);
  const { membershipId, ...body } = proposal;
  if (membershipId) assert.equal(path, "/memberships/" + membershipId + "/end");
  return admin.reviewed("/iam/departments", action, proposal, {
    id,
    version: row.version,
    path,
    method: "POST",
    body,
  });
}

// 所有选择器都按具体用途核权，加入成员时过滤已存在的关系。
const excluded = await admin.ok(
  "/iam/user-options?purpose=MEMBER_ADD&departmentId=" +
    alpha.id +
    "&q=" +
    prefix,
);
assert.deepEqual(
  excluded.map((row) => row.id),
  [assistant.id],
);
const candidates = await admin.ok(
  "/iam/user-options?purpose=DEPARTMENT_MANAGER&q=" + prefix + "%20member",
);
assert.deepEqual(
  candidates.map((row) => row.id),
  [member.id],
);
for (const purpose of ["USER_CREATE", "USER_ASSIGN", "USER_ENABLE"]) {
  const options = await admin.ok(
    "/iam/role-options?purpose=" +
      purpose +
      "&userId=" +
      member.id +
      "&q=" +
      prefix,
  );
  assert.equal(options.length, 1);
  assert.equal(options[0].id, role.id);
  assert.equal(options[0].selectable, true);
}
for (const purpose of [
  "USER_CREATE",
  "USER_TRANSFER",
  "DEPARTMENT_EDIT",
  "MEMBER_TRANSFER",
  "USER_ENABLE",
]) {
  const options = await admin.ok(
    "/iam/department-options?purpose=" +
      purpose +
      "&selectedIds=" +
      alpha.id +
      "&q=" +
      prefix,
  );
  assert.deepEqual(
    new Set(options.map((row) => row.id)),
    new Set([alpha.id, beta.id, child.id]),
  );
}
assert.equal((await admin.ok("/iam/roles/" + role.id + "/members")).total, 1);
assert.equal(
  (await admin.ok("/iam/departments/" + alpha.id + "/children")).items[0].id,
  child.id,
);
assert.equal(
  (await admin.ok("/iam/departments/" + child.id + "/children")).total,
  0,
);
console.log("PASS 选择器用途、排除已在任成员、角色与子部门回读");

// 新增兼任、移出和再次加入，不能沿用上次的关系标识。
const add = async () =>
  change(beta.id, "ADD_SECONDARY", "/secondary-members", {
    members: [{ userId: member.id, version: (await user(member.id)).version }],
    reason: "验证兼任转主部门",
  });
await add();
const secondary = (await members(beta.id)).items.find(
  (person) => person.id === member.id,
);
const relation = secondary.matchingMemberships[0];
await change(
  beta.id,
  "END_MEMBERSHIP",
  "/memberships/" + relation.id + "/end",
  {
    membershipId: relation.id,
    userExpectedVersion: secondary.version,
    reason: "移出兼任",
  },
);
assert.deepEqual(
  (await members(beta.id)).items.map((row) => row.id),
  [assistant.id],
);
await add();
const updated = (await members(beta.id)).items.find(
  (person) => person.id === member.id,
);
assert.notEqual(updated.matchingMemberships[0].id, relation.id);
console.log("PASS 兼任结束与重新加入保留独立关系");

// 迁移全部直属成员，目标已有兼任的人员只保留唯一主部门。
await change(alpha.id, "MOVE_MEMBERS", "/member-transfers", {
  destination: await target(beta.id),
  members: (await members(alpha.id)).items.map((row) => ({
    userId: row.id,
    version: row.version,
  })),
  reason: "整批迁移成员",
});
assert.equal((await members(alpha.id)).total, 0);
const moved = (await members(beta.id)).items.filter(
  (person) => person.id === member.id,
);
assert.equal(moved.length, 1);
assert.equal(moved[0].matchingMemberships.length, 1);
assert.equal((await user(member.id)).primaryDepartment.id, beta.id);

// 迁移子部门后复核原父级清空、实际父级和列表一致。
await change(alpha.id, "MOVE_CHILDREN", "/child-transfers", {
  destination: await target(beta.id),
  children: [await target(child.id)],
  reason: "整批迁移下级部门",
});
assert.equal((await dept(child.id)).parent.id, beta.id);
assert.equal(
  (await admin.ok("/iam/departments/" + alpha.id + "/children")).total,
  0,
);
assert.equal(
  (await admin.ok("/iam/departments/" + beta.id + "/children")).items[0].id,
  child.id,
);
console.log("PASS 主兼任合并、整批迁移及父级关系核对");
