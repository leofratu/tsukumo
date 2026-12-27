"""Un certificado emitido con cryptography 47 se sigue leyendo y su pin no cambia."""

from __future__ import annotations

from pathlib import Path

from cryptography import x509

from nucleo.tlsutil import pin_of_certificate

# Solo el certificado, que es público: la clave no se guarda en el repo.
CERTIFICADO = Path(__file__).parent / "datos" / "cert_cryptography_47.pem"
PIN = "sha256/UdoLXnHQGYDO0RfKWghfnpajrH72C3MU0TkwKoqOwIs="


def test_certificado_anterior_conserva_su_pin() -> None:
    certificado = x509.load_pem_x509_certificate(CERTIFICADO.read_bytes())

    assert pin_of_certificate(certificado) == PIN
