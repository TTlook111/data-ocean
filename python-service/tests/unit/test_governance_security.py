"""
核对机器签名私钥复用及同一路径换钥时的行为。
"""

from unittest.mock import Mock

import jwt
from cryptography.hazmat.primitives.asymmetric.rsa import generate_private_key
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat

from dataocean_ai.governance import security


def test_worker_signatures_reuse_parsed_key_and_follow_file_rotation(monkeypatch, tmp_path):
    """
    同一密钥只解析一次。文件内容替换后使用新密钥，令牌仍通过原协议验签。
    """
    path = tmp_path / "worker.pem"
    monkeypatch.setenv("AI_WORKER_PRIVATE_KEY", str(path))
    parse = Mock(wraps=security.load_pem_private_key)
    monkeypatch.setattr(security, "load_pem_private_key", parse)

    def install_key():
        """
        写入仅用于当前测试的合成 RSA 私钥。
        """
        key = generate_private_key(65537, 2048)
        path.write_bytes(key.private_bytes(Encoding.PEM, PrivateFormat.PKCS8, NoEncryption()))
        return key.public_key()

    def check_signed_token(public):
        """
        验证实际签发令牌仍携带现有的机器身份与时限。
        """
        token = security.worker_token()
        claims = jwt.decode(
            token,
            public,
            algorithms=["RS256"],
            audience="dataocean-java",
            issuer="dataocean-python",
            subject="governance-worker",
        )
        assert jwt.get_unverified_header(token)["kid"] == "dataocean-python"
        assert claims["exp"] - claims["iat"] == 300

    security._worker_signing_key.cache_clear()
    try:
        # 同一份内容的签名调用共用解析后的密钥。
        public = install_key()
        check_signed_token(public)
        check_signed_token(public)
        assert parse.call_count == 1

        # 即使路径相同，替换后的内容也立即用于实际签名。
        check_signed_token(install_key())
        assert parse.call_count == 2
    finally:
        # 测试密钥不在其他测试用例的进程缓存中保留。
        security._worker_signing_key.cache_clear()
