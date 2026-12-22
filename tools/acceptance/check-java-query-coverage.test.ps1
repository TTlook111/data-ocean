[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
# 原生退出码由本测试显式断言，不受调用会话的错误偏好影响。
$PSNativeCommandUseErrorActionPreference = $false
$repository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$testId = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-coverage-test-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$fixture = (New-Item -ItemType Directory -Path (Join-Path $repository "output/check/$testId") -Force).FullName
$fixtureTools = Join-Path $fixture 'tools'
$fixtureBackend = Join-Path $fixture 'backend'
$reports = Join-Path $fixture 'reports'
$fixtureBin = Join-Path $fixture 'bin'
New-Item -ItemType Directory -Path (Join-Path $fixtureTools 'acceptance'), $fixtureBackend, $reports, $fixtureBin,
    (Join-Path $fixture 'python-service'), (Join-Path $fixture 'frontend') -Force | Out-Null
Copy-Item -LiteralPath (Join-Path $repository 'tools/check.ps1') -Destination $fixtureTools
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'check-query-coverage.ps1') -Destination (Join-Path $fixtureTools 'acceptance')

# 在隔离目录模拟 Maven 的退出码和报告产出，直接运行真实检查入口，无需改动项目 Wrapper。
@'
$ErrorActionPreference = 'Stop'
if ($env:DATAOCEAN_COVERAGE_TEST_GOAL -ne 'verify') {
    # Spotless 等非覆盖率动作在本测试中均正常返回。
    exit 0
}
$location = $env:DATAOCEAN_COVERAGE_TEST_BUILD_DIR
if (!$location) {
    throw '测试未收到独立构建目录'
}
$report = Join-Path $location 'query-coverage/jacoco.xml'
if ($env:DATAOCEAN_COVERAGE_TEST_REPORT -eq 'DIRECTORY') {
    # 报告位置是目录时也必须被判定为未测到有效报告。
    New-Item -ItemType Directory -Path $report -Force | Out-Null
} elseif ($env:DATAOCEAN_COVERAGE_TEST_REPORT) {
    # 只向本次独立构建目录写入指定的模拟报告。
    New-Item -ItemType Directory -Path (Split-Path -Parent $report) -Force | Out-Null
    Copy-Item -LiteralPath $env:DATAOCEAN_COVERAGE_TEST_REPORT -Destination $report
}
exit ([int]$env:DATAOCEAN_COVERAGE_TEST_MAVEN_EXIT)
'@ | Set-Content -LiteralPath (Join-Path $fixtureBackend 'coverage-fixture.ps1') -Encoding utf8

if ($IsWindows) {
    # Windows Wrapper 提取原始参数，避免 PowerShell -File 拆分参数内的盘符冒号。
    @'
@echo off
setlocal
set "DATAOCEAN_COVERAGE_TEST_BUILD_DIR="
set "DATAOCEAN_COVERAGE_TEST_GOAL="
:arguments
if "%~1"=="" goto run
set "argument=%~1"
if "%argument:~0,28%"=="-Ddataocean.build.directory=" set "DATAOCEAN_COVERAGE_TEST_BUILD_DIR=%argument:~28%"
if "%argument%"=="-Ddataocean.build.directory" (
    set "DATAOCEAN_COVERAGE_TEST_BUILD_DIR=%~2"
    shift
)
if "%argument%"=="verify" set "DATAOCEAN_COVERAGE_TEST_GOAL=verify"
shift
goto arguments
:run
pwsh -NoProfile -NonInteractive -File "%~dp0coverage-fixture.ps1"
exit /b %ERRORLEVEL%
'@ | Set-Content -LiteralPath (Join-Path $fixtureBackend 'mvnw.cmd') -Encoding utf8
    # 模拟其它两端的正常检查及 Python 覆盖率报告，供 All 入口验证跨端隔离。
    @'
@echo off
:arguments
if "%~1"=="" goto done
if "%~1"=="-o" (
    > "%~2" echo {"files":{"src/dataocean_ai/query/fixture.py":{}},"totals":{"covered_lines":90,"num_statements":100,"covered_branches":9,"num_branches":10}}
    shift
)
shift
goto arguments
:done
echo Python fixture invoked
exit /b 0
'@ | Set-Content -LiteralPath (Join-Path $fixtureBin 'uv.cmd') -Encoding utf8
    @'
@echo off
echo Frontend fixture invoked
exit /b 0
'@ | Set-Content -LiteralPath (Join-Path $fixtureBin 'npm.cmd') -Encoding utf8
} else {
    # 非 Windows 保持检查入口约定的 Bash Wrapper 调用方式。
    @'
#!/usr/bin/env bash
export DATAOCEAN_COVERAGE_TEST_BUILD_DIR= DATAOCEAN_COVERAGE_TEST_GOAL=
for argument in "$@"; do
    case "$argument" in
        -Ddataocean.build.directory=*) export DATAOCEAN_COVERAGE_TEST_BUILD_DIR="${argument#*=}" ;;
        verify) export DATAOCEAN_COVERAGE_TEST_GOAL=verify ;;
    esac
done
pwsh -NoProfile -NonInteractive -File "$(dirname "$0")/coverage-fixture.ps1"
exit $?
'@ | Set-Content -LiteralPath (Join-Path $fixtureBackend 'mvnw') -Encoding utf8
    @'
#!/usr/bin/env bash
while [ "$#" -gt 0 ]; do
    if [ "$1" = '-o' ]; then
        printf '%s\n' '{"files":{"src/dataocean_ai/query/fixture.py":{}},"totals":{"covered_lines":90,"num_statements":100,"covered_branches":9,"num_branches":10}}' > "$2"
        shift
    fi
    shift
done
echo 'Python fixture invoked'
'@ | Set-Content -LiteralPath (Join-Path $fixtureBin 'uv') -Encoding utf8
    @'
#!/usr/bin/env bash
echo 'Frontend fixture invoked'
'@ | Set-Content -LiteralPath (Join-Path $fixtureBin 'npm') -Encoding utf8
    # 仅给隔离夹具中的模拟工具增加执行权限。
    & chmod +x (Join-Path $fixtureBin 'uv') (Join-Path $fixtureBin 'npm')
    if ($LASTEXITCODE -ne 0) { throw '无法准备跨端检查夹具' }
}

# 构造与 JaCoCo 相同的顶层累计计数，避免依赖真实 Java 测试的覆盖比例。
function New-CoverageReport {
    param([int]$LineCovered, [int]$LineMissed, [int]$BranchCovered, [int]$BranchMissed)
    return @"
<report name="fixture"><package name="com/dataocean/module/query/service">
<counter type="LINE" covered="$LineCovered" missed="$LineMissed" />
<counter type="BRANCH" covered="$BranchCovered" missed="$BranchMissed" />
</package><package name="com/dataocean/module/query/constants" />
<counter type="LINE" covered="$LineCovered" missed="$LineMissed" />
<counter type="BRANCH" covered="$BranchCovered" missed="$BranchMissed" />
</report>
"@
}

$samples = @{
    'pass.xml' = New-CoverageReport 90 10 90 10
    'low-line.xml' = New-CoverageReport 899999 100001 90 10
    'low-branch.xml' = New-CoverageReport 90 10 89 11
    'zero.xml' = New-CoverageReport 0 0 90 10
    'broken.xml' = '<report>'
    'missing-counter.xml' = '<report><package name="com/dataocean/module/query"/><counter type="LINE" covered="100" missed="0"/></report>'
    'missing-count.xml' = '<report><package name="com/dataocean/module/query"/><counter type="LINE" covered="100"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'invalid-count.xml' = '<report><package name="com/dataocean/module/query"/><counter type="LINE" covered="89.9" missed="10"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'duplicate-counter.xml' = '<report><package name="com/dataocean/module/query"/><counter type="LINE" covered="100" missed="0"/><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'wrong-scope.xml' = '<report><package name="com/dataocean/module/iam"/><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'nested-scope.xml' = '<report><package name="com/dataocean/module/query"/><group name="other"><package name="com/dataocean/module/iam"/></group><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'duplicate-package.xml' = '<report><package name="com/dataocean/module/query"/><package name="com/dataocean/module/query"/><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'inconsistent-summary.xml' = '<report><package name="com/dataocean/module/query"><counter type="LINE" covered="1" missed="99"/><counter type="BRANCH" covered="1" missed="99"/></package><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
    'missing-package-count.xml' = '<report><package name="com/dataocean/module/query"><counter type="LINE" covered="100"/><counter type="BRANCH" covered="100" missed="0"/></package><counter type="LINE" covered="100" missed="0"/><counter type="BRANCH" covered="100" missed="0"/></report>'
}
foreach ($sample in $samples.GetEnumerator()) {
    # 所有输入只写入隔离夹具，真实构建报告不参与模拟。
    $sample.Value | Set-Content -LiteralPath (Join-Path $reports $sample.Key) -Encoding utf8
}

# 即使项目默认 target 中有旧的达标报告，本次未产生新报告也必须失败。
$stale = Join-Path $fixtureBackend 'target/query-coverage'
New-Item -ItemType Directory -Path $stale -Force | Out-Null
Copy-Item -LiteralPath (Join-Path $reports 'pass.xml') -Destination (Join-Path $stale 'jacoco.xml')

$unmeasured = 'Java 问数覆盖率未测到有效报告'
$under = 'Java 问数覆盖率已测到但未达标'
$passed = 'Java 构建成功，问数行和分支覆盖率已测到且达标'
$cases = @(
    @{ name = '双项恰好达标'; report = 'pass.xml'; build = 0; result = 0; message = $passed }
    @{ name = '无本轮报告，存在旧报告'; report = ''; build = 0; result = 1; message = $unmeasured }
    @{ name = '报告位置为目录'; report = 'DIRECTORY'; build = 0; result = 1; message = $unmeasured }
    @{ name = '报告 XML 损坏'; report = 'broken.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '缺少分支计数'; report = 'missing-counter.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '缺少计数属性'; report = 'missing-count.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '非整数计数'; report = 'invalid-count.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '重复的行计数'; report = 'duplicate-counter.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '范围不是问数包'; report = 'wrong-scope.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '汇总混入其他组和包'; report = 'nested-scope.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '重复的包身份'; report = 'duplicate-package.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '顶层计数与包实际计数不一致'; report = 'inconsistent-summary.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '包级计数属性缺失'; report = 'missing-package-count.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '没有实际行计数'; report = 'zero.xml'; build = 0; result = 1; message = $unmeasured }
    @{ name = '行不达标，显示四舍五入为 90%'; report = 'low-line.xml'; build = 0; result = 1; message = $under }
    @{ name = '分支不达标'; report = 'low-branch.xml'; build = 0; result = 1; message = $under }
    @{ name = 'Maven 覆盖检查失败但已生成报告'; report = 'low-branch.xml'; build = 1; result = 1; message = $under }
    @{ name = 'Maven 构建失败但报告达标'; report = 'pass.xml'; build = 1; result = 1; message = 'Java 问数覆盖率已测到且达标，构建未通过' }
    @{ name = 'Maven 构建失败且无报告'; report = ''; build = 1; result = 1; message = $unmeasured }
)

$previousReport = $env:DATAOCEAN_COVERAGE_TEST_REPORT
$previousExit = $env:DATAOCEAN_COVERAGE_TEST_MAVEN_EXIT
$previousPath = $env:PATH
try {
    foreach ($case in $cases) {
        # 每次使用真实入口创建新的独立构建目录，并断言其外部可见的退出状态及诊断。
        $env:DATAOCEAN_COVERAGE_TEST_REPORT = if (!$case.report -or $case.report -eq 'DIRECTORY') { $case.report } else { Join-Path $reports $case.report }
        $env:DATAOCEAN_COVERAGE_TEST_MAVEN_EXIT = [string]$case.build
        $output = & pwsh -NoProfile -NonInteractive -File (Join-Path $fixtureTools 'check.ps1') -Lane Java -FullJavaFormat 2>&1 | Out-String
        $code = $LASTEXITCODE
        if ($code -ne $case.result -or !$output.Contains($case.message) -or ($case.build -ne 0 -and !$output.Contains('返回退出码 1'))) {
            throw "失败 ($($case.name))，预期退出 $($case.result)，实际退出 $code。`n$output"
        }
        Write-Host "通过 ($($case.name))"
    }

    # All 入口必须在 Java 达标或失败后均继续执行原有 Python、前端检查流程。
    $env:PATH = "$fixtureBin$([IO.Path]::PathSeparator)$previousPath"
    $npm = if ($IsWindows) { 'npm.cmd' } else { 'npm' }
    foreach ($program in @('uv', $npm)) {
        $resolved = Get-Command $program -CommandType Application -ErrorAction Stop | Select-Object -First 1
        if ((Split-Path -Parent $resolved.Source) -ne $fixtureBin) {
            throw "跨端夹具未绑定模拟工具 $program"
        }
    }
    $allCases = @(
        @{ name = '三端联查 Java 达标'; report = Join-Path $reports 'pass.xml'; result = 0 }
        @{ name = '三端联查 Java 无报告'; report = ''; result = 1 }
    )
    foreach ($case in $allCases) {
        $env:DATAOCEAN_COVERAGE_TEST_REPORT = $case.report
        $env:DATAOCEAN_COVERAGE_TEST_MAVEN_EXIT = '0'
        $output = & pwsh -NoProfile -NonInteractive -File (Join-Path $fixtureTools 'check.ps1') -Lane All -FullJavaFormat 2>&1 | Out-String
        $code = $LASTEXITCODE
        if ($code -ne $case.result -or !$output.Contains('Python fixture invoked') -or !$output.Contains('Frontend fixture invoked') -or
            !$output.Contains('"module": "Python"') -or ($case.result -eq 1 -and $output -notmatch '(?m)^未通过的端 Java\s*$')) {
            throw "失败 ($($case.name))，预期退出 $($case.result)，实际退出 $code。`n$output"
        }
        Write-Host "通过 ($($case.name))"
    }
} finally {
    # 恢复调用会话中原有的环境变量，隔离日志留在本次检查目录。
    $env:DATAOCEAN_COVERAGE_TEST_REPORT = $previousReport
    $env:DATAOCEAN_COVERAGE_TEST_MAVEN_EXIT = $previousExit
    $env:PATH = $previousPath
}
Write-Host "Java 问数覆盖率检查回归全部通过 ($($cases.Count + $allCases.Count) 项)。夹具目录 $fixture"
