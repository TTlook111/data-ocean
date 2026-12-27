"""
跨端文本协议采用与 Java、浏览器一致的 UTF-16 位置和长度。
"""


def utf16_units(text: str) -> int:
    """
    按无字节序标记的双字节单元计数，补充平面字符占用两个位置。
    """
    return len(text.encode("utf-16-le")) // 2
