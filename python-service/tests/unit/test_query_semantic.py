"""
按独立业务状态验证新协议及旧协议的恢复边界。
"""

import pytest

from dataocean_ai.query.contracts import Intent
from dataocean_ai.query.reading import Reading, checked


def test_read_demand():
    """
    同一问题保留原文依据，不能把计量与展示混合。
    """
    r = Reading(
        kind="NEW",
        metric="载重",
        changes={"period": "UNSET", "output": "VALUE", "grain": "DAY", "unit": "吨"},
    )
    intent = checked(r, "逐日载重多少吨", [])
    assert intent.changes.grain == "DAY"
    assert intent.changes.unit == "吨"
    assert "changes" not in Intent(retrievalQuery="原有问题").model_dump()
    with pytest.raises(ValueError):
        # 用户没有提到的度量不得进入状态。
        checked(r, "逐日收入是多少", [])
