-- 与原执行编号一起记录可跨进程核实的源端身份。历史轮次保留缺失状态。
ALTER TABLE qry_request ADD COLUMN source_session JSON NULL;
