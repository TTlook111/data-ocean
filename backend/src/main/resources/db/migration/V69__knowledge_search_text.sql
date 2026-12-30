-- 检索与重排只读取当次构建冻结的同版术语。旧代次保持原有正文和摘要。
ALTER TABLE kn_release_build_chunk
    ADD COLUMN search_text MEDIUMTEXT NULL;
