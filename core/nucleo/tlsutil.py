"""Certificado autofirmado y pin SPKI sha256 del certificado de hoja."""

from __future__ import annotations

import base64
import hashlib
import ipaddress
import ssl
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .fsutil import revisar_migracion, write_private

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID


class EncryptedKeyError(ValueError):
    def __init__(self) -> None:
        super().__init__("key.pem de server.data_dir está cifrada; Core necesita la clave sin contraseña")


def load_or_create(data_dir: Path, host: str) -> tuple[Path, Path]:
    revisar_migracion(data_dir)
    data_dir.mkdir(parents=True, exist_ok=True)
    cert_path = data_dir / "cert.pem"
    key_path = data_dir / "key.pem"
    if cert_path.is_file() and key_path.is_file():
        check_key_mode(key_path)
        return cert_path, key_path
    key = key_without_certificate(cert_path, key_path)
    new_key = key is None
    if new_key:
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    now = datetime.now(timezone.utc)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host[:64] or "nucleo")])
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=3650))
        .add_extension(_san(host), critical=False)
        .sign(key, hashes.SHA256())
    )
    if new_key:
        write_private(
            key_path,
            key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.TraditionalOpenSSL,
                serialization.NoEncryption(),
            ),
        )
    write_private(cert_path, certificate.public_bytes(serialization.Encoding.PEM))
    return cert_path, key_path


def key_without_certificate(cert_path: Path, key_path: Path) -> rsa.RSAPrivateKey | None:
    """Sin el par completo: la clave que se reutiliza, o None si toca un par nuevo. No escribe."""
    if key_path.is_dir():
        raise ValueError("server.data_dir: key.pem es una carpeta")
    if not key_path.is_file():
        if cert_path.is_file():
            raise ValueError(
                "server.data_dir: falta key.pem y cert.pem sigue ahí. Restaura key.pem de un respaldo;"
                " si borras cert.pem se genera un par nuevo y hay que enrolar la app otra vez"
            )
        if key_path.is_symlink():
            raise ValueError("server.data_dir: key.pem es un enlace simbólico roto")
        return None
    check_key_mode(key_path)
    try:
        key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    except TypeError as exc:
        raise EncryptedKeyError() from exc
    except ValueError as exc:
        raise ValueError("key.pem de server.data_dir no se puede cargar") from exc
    if not isinstance(key, rsa.RSAPrivateKey):
        raise ValueError("key.pem de server.data_dir no es una clave RSA")
    return key


def load_pair(cert_path: Path, key_path: Path) -> tuple[ssl.SSLContext, x509.Certificate]:
    """Lee el par como lo usa el servidor; falla si no sirve. No escribe."""
    certificate = x509.load_pem_x509_certificate(cert_path.read_bytes())
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    # Sin este callback, OpenSSL pide la contraseña por la terminal y se queda esperando.
    context.load_cert_chain(cert_path, key_path, password=_refuse_password)
    return context, certificate


def _refuse_password() -> str:
    raise EncryptedKeyError()


def check_key_mode(key_path: Path) -> None:
    mode = key_path.stat().st_mode & 0o777
    if mode not in (0o600, 0o400):
        raise ValueError("la clave privada tiene que ser 0600 o 0400")


def pin_of_certificate(certificate: x509.Certificate) -> str:
    spki = certificate.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    digest = hashlib.sha256(spki).digest()
    return "sha256/" + base64.b64encode(digest).decode("ascii")


def _san(host: str) -> x509.SubjectAlternativeName:
    try:
        address = ipaddress.ip_address(host.split("%", 1)[0])
    except ValueError:
        return x509.SubjectAlternativeName([x509.DNSName(host)])
    return x509.SubjectAlternativeName([x509.IPAddress(address)])
