"""检查独立健康入口、业务进程配置校验及日志输出隔离。"""

import logging
import time

import pytest

from dataocean_ai.core.config import GovernanceSettings
from dataocean_ai.core.logging import configure_logging


def test_health_only_api_does_not_silently_enable_worker():
    """没有业务配置时仍可提供健康入口，Worker 必须明确指出必要配置。"""
    config = GovernanceSettings()
    config.validate_startup(worker=False)
    with pytest.raises(SystemExit) as error:
        config.validate_startup(worker=True)
    assert all(
        name in str(error.value)
        for name in ("AI_QUEUE_URL", "AI_JAVA_URL", "AI_WORKER_PRIVATE_KEY")
    )
    assert "AI_JAVA_PUBLIC_KEY" not in str(error.value)


def test_missing_files_can_be_provided_before_next_startup(tmp_path, monkeypatch):
    """凭据只核对文件存在性。初始化失败不得打印地址、凭据和本机路径。"""
    signing = tmp_path / "worker"
    verification = tmp_path / "api"
    monkeypatch.setenv("AI_QUEUE_URL", "redis://private-fixture.invalid/3")
    monkeypatch.setenv("AI_JAVA_URL", "http://127.0.0.1:18200")
    monkeypatch.setenv("AI_QUEUE_PREFIX", "isolated-fixture")
    monkeypatch.setenv("AI_WORKER_PRIVATE_KEY", str(signing))
    monkeypatch.setenv("AI_JAVA_PUBLIC_KEY", str(verification))
    config = GovernanceSettings.from_environment()
    assert config.namespace == "isolated-fixture"
    with pytest.raises(SystemExit) as error:
        config.validate_startup(worker=False)
    message = str(error.value)
    assert "AI_WORKER_PRIVATE_KEY" in message and "AI_JAVA_PUBLIC_KEY" in message
    assert str(tmp_path) not in message and "private-fixture" not in message
    assert "private-fixture" not in repr(config)
    signing.touch()
    config.validate_startup(worker=True)
    with pytest.raises(SystemExit, match="AI_JAVA_PUBLIC_KEY"):
        config.validate_startup(worker=False)
    verification.touch()
    config.validate_startup(worker=False)


@pytest.mark.parametrize("destination", ["stdout", "stderr"])
def test_restarting_logging_replaces_output_stream_once(monkeypatch, capsys, destination):
    """重新配置后同一消息只能输出一次，日志时间应明确使用 UTC。"""

    # 隔离进程根日志配置，不关闭测试运行器和宿主环境的日志处理器。
    root = logging.getLogger()
    monkeypatch.setattr(root, "handlers", [])
    monkeypatch.setattr(root, "level", root.level)
    monkeypatch.setattr(logging.Formatter, "converter", time.localtime)
    try:
        configure_logging("INFO", "stderr")
        configure_logging("WARNING", destination)
        root.info("not-visible")
        root.warning("one-restart")
        captured = capsys.readouterr()
        selected, other = (
            (captured.out, captured.err)
            if destination == "stdout"
            else (captured.err, captured.out)
        )
        assert not other and "not-visible" not in selected
        assert selected.count("one-restart") == 1
        assert "Z WARNING root one-restart" in selected
        assert logging.Formatter.converter is time.gmtime
    finally:
        # 释放本例创建的流引用，宿主处理器由 monkeypatch 恢复。
        for handler in list(root.handlers):
            root.removeHandler(handler)
            handler.close()
