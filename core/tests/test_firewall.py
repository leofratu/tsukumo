"""Pruebas de la unidad y del instalador del firewall de Core."""

from __future__ import annotations

import os
import shutil
import signal
import subprocess
import time
from pathlib import Path

import pytest

CORE = Path(__file__).resolve().parents[1]
DEPLOY = CORE / "deploy"
SCRIPT = DEPLOY / "instalar-firewall.sh"
PLANTILLA = DEPLOY / "core-port.nft"
UNIDAD = DEPLOY / "nucleo-firewall.service"

IP_TABLET = "192.0.2.10"
IP_CORE = "192.0.2.20"
MAC_TABLET = "02:00:5e:10:20:30"

IP_TABLET_B4 = "192.0.2.30"
MAC_TABLET_B4 = "02:00:00:00:00:30"

LISTA_B4 = """table inet nucleo {
\tchain input {
\t\ttype filter hook input priority filter - 10; policy accept;
\t\tiif "lo" accept
\t\tip daddr 192.0.2.20 tcp dport 8443 ip saddr 192.0.2.30 accept
\t\tip daddr 192.0.2.20 tcp dport 8443 drop
\t\tip saddr 192.0.2.30 tcp dport { 22, 443, 8123 } drop
\t\tether saddr 02:00:00:00:00:30 meta nfproto ipv6 tcp dport { 22, 443, 8123 } drop
\t}
}
"""

LISTA_B4_INTERCAMBIADA = LISTA_B4.replace(
    "ip daddr 192.0.2.20 tcp dport 8443 ip saddr 192.0.2.30 accept",
    "ip daddr 192.0.2.30 tcp dport 8443 ip saddr 192.0.2.20 accept",
)

LISTA_B4_EXTRA = LISTA_B4.replace(
    "\t}\n}\n",
    "\t}\n\tchain extra {\n\t\ttype filter hook forward priority 0; policy accept;\n\t}\n}\n",
)

LISTA_B4_TIPO = LISTA_B4.replace("priority filter - 10", "priority 0")

LISTA_MANUAL = """table inet nucleo {
\tchain input {
\t\ttype filter hook input priority filter - 10; policy accept;
\t\tip saddr 192.0.2.44 tcp dport 9999 accept
\t}
}
"""

CONTENIDO_ARCHIVO_VIEJO = "# archivo viejo distinto de la tabla viva\ntable inet nucleo {\n}\n"
UNIDAD_VIEJA = "[Unit]\nDescription=unidad anterior\n"


def correr(*argumentos: str, env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    entorno = os.environ.copy()
    if env:
        entorno.update(env)
    return subprocess.run(
        [shutil.which("bash") or "bash", str(SCRIPT), *argumentos],
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )


def valores(
    tablet: str = IP_TABLET,
    core: str = IP_CORE,
    mac: str = MAC_TABLET,
    *,
    extra: tuple[str, ...] = ("--dry-run",),
) -> tuple[str, ...]:
    return (
        "--tablet-ip",
        tablet,
        "--core-ip",
        core,
        "--tablet-mac",
        mac,
        *extra,
    )


def _ejecutable(ruta: Path, texto: str) -> None:
    ruta.write_text(texto)
    ruta.chmod(0o755)


def test_el_instalador_es_ejecutable() -> None:
    assert SCRIPT.stat().st_mode & 0o111


def test_dry_run_renderiza_las_reglas_sin_marcadores() -> None:
    resultado = correr(*valores())
    assert resultado.returncode == 0, resultado.stderr
    salida = resultado.stdout
    assert f"tcp dport 8443 ip saddr {IP_TABLET} ip daddr {IP_CORE} accept" in salida
    assert f"tcp dport 8443 ip daddr {IP_CORE} drop" in salida
    assert f"ip saddr {IP_TABLET} tcp dport {{ 22, 443, 8123 }} drop" in salida
    assert f"ether saddr {MAC_TABLET} meta nfproto ipv6 tcp dport {{ 22, 443, 8123 }} drop" in salida
    assert "iif \"lo\" accept" in salida
    assert "<IP_DE_LA_TABLET>" not in salida
    assert "<IP_LAN_DE_CORE>" not in salida
    assert "<MAC_DE_LA_TABLET>" not in salida


def test_dry_run_normaliza_la_mac_a_minusculas() -> None:
    resultado = correr(*valores(mac="02:00:5E:10:20:30"))
    assert resultado.returncode == 0, resultado.stderr
    assert "ether saddr 02:00:5e:10:20:30" in resultado.stdout
    assert "02:00:5E:10:20:30" not in resultado.stdout


def test_dry_run_no_usa_sudo(tmp_path: Path) -> None:
    falso = tmp_path / "bin"
    falso.mkdir()
    _ejecutable(falso / "sudo", "#!/bin/sh\nexit 99\n")
    resultado = correr(*valores(), env={"PATH": f"{falso}:{os.environ['PATH']}"})
    assert resultado.returncode == 0, resultado.stderr
    assert "simulación" in resultado.stdout


def test_dry_run_es_determinista() -> None:
    assert correr(*valores()).stdout == correr(*valores()).stdout


def _ip_falsa(tmp_path: Path, direccion: str) -> Path:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir(exist_ok=True)
    direccionario = tmp_path / "direcciones.txt"
    direccionario.write_text(f"2: eth0    inet {direccion}/24 brd 192.0.2.255 scope global eth0\n")
    _ejecutable(
        bin_dir / "ip",
        """#!/bin/sh
cat "$IP_ADDRS"
""",
    )
    return bin_dir


def test_dry_run_avisa_si_la_ip_no_es_local(tmp_path: Path) -> None:
    bin_dir = _ip_falsa(tmp_path, "192.0.2.99")
    resultado = correr(
        *valores(),
        env={"PATH": f"{bin_dir}:{os.environ['PATH']}", "IP_ADDRS": str(tmp_path / "direcciones.txt")},
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "aviso" in resultado.stderr
    assert "no está entre las direcciones locales" in resultado.stderr


def test_dry_run_acepta_la_ip_local(tmp_path: Path) -> None:
    bin_dir = _ip_falsa(tmp_path, IP_CORE)
    resultado = correr(
        *valores(),
        env={"PATH": f"{bin_dir}:{os.environ['PATH']}", "IP_ADDRS": str(tmp_path / "direcciones.txt")},
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "no está entre las direcciones locales" not in resultado.stderr


@pytest.mark.parametrize(
    "tablet,core,motivo",
    [
        ("224.0.0.1", IP_CORE, "multicast"),
        ("239.255.255.255", IP_CORE, "multicast"),
        ("127.0.0.1", IP_CORE, "loopback"),
        (IP_TABLET, "127.0.0.2", "loopback"),
        ("169.254.1.1", IP_CORE, "169.254.0.0/16"),
        (IP_TABLET, "169.254.0.10", "169.254.0.0/16"),
    ],
)
def test_rechaza_rangos_reservados(tablet: str, core: str, motivo: str) -> None:
    resultado = correr(*valores(tablet=tablet, core=core))
    assert resultado.returncode != 0
    assert motivo in resultado.stderr


@pytest.mark.parametrize(
    "tablet",
    [
        "192.0.2",
        "192.0.2.256",
        "192.0.2.01",
        "192.0.2.-1",
        "192.0.2.1/24",
        "0.0.0.0",
        "255.255.255.255",
        "::1",
        " 192.0.2.1",
        "192.0.2.1 ",
        "192.0.2.1; nft flush ruleset",
        "192.0.2.1\nflush ruleset",
        "192.0.2.1\tflush ruleset",
        "<IP_DE_LA_TABLET>",
        "192.0.2.1 # comentario",
    ],
)
def test_rechaza_ipv4_de_la_tablet_invalidas(tablet: str) -> None:
    resultado = correr(*valores(tablet=tablet))
    assert resultado.returncode != 0
    assert "no es una IPv4 válida" in resultado.stderr
    assert "<IP_DE_LA_TABLET>" not in resultado.stdout


@pytest.mark.parametrize(
    "core",
    ["192.0.2", "192.0.2.999", "192.0.02.20", "no-es-ip", "192.0.2.20; nft list ruleset"],
)
def test_rechaza_ipv4_de_core_invalidas(core: str) -> None:
    resultado = correr(*valores(core=core))
    assert resultado.returncode != 0
    assert "no es una IPv4 válida" in resultado.stderr


@pytest.mark.parametrize(
    "mac",
    [
        "02:00:5e:10:20",
        "02:00:5e:10:20:30:40",
        "gg:00:5e:10:20:30",
        "02-00-5e-10-20-30",
        "01:00:5e:10:20:30",
        "00:00:00:00:00:00",
        "ff:ff:ff:ff:ff:ff",
        "02:00:5e:10:20:30; nft flush ruleset",
        "02:00:5e:10:20:30\nflush ruleset",
        "<MAC_DE_LA_TABLET>",
    ],
)
def test_rechaza_mac_invalidas(mac: str) -> None:
    resultado = correr(*valores(mac=mac))
    assert resultado.returncode != 0
    assert "no es una MAC válida" in resultado.stderr


def test_no_acepta_tablet_y_core_iguales() -> None:
    resultado = correr(*valores(core=IP_TABLET))
    assert resultado.returncode != 0
    assert "no pueden ser iguales" in resultado.stderr


@pytest.mark.parametrize(
    "faltante",
    [
        ("--core-ip", IP_CORE, "--tablet-mac", MAC_TABLET),
        ("--tablet-ip", IP_TABLET, "--tablet-mac", MAC_TABLET),
        ("--tablet-ip", IP_TABLET, "--core-ip", IP_CORE),
        (),
    ],
)
def test_exige_las_tres_opciones(faltante: tuple[str, ...]) -> None:
    resultado = correr(*faltante, "--dry-run")
    assert resultado.returncode != 0
    assert "falta --" in resultado.stderr


def test_rechaza_valores_vacios() -> None:
    for opcion in ("--tablet-ip", "--core-ip", "--tablet-mac"):
        argumentos = [
            "--tablet-ip",
            IP_TABLET,
            "--core-ip",
            IP_CORE,
            "--tablet-mac",
            MAC_TABLET,
        ]
        indice = argumentos.index(opcion)
        argumentos[indice + 1] = ""
        resultado = correr(*argumentos, "--dry-run")
        assert resultado.returncode != 0
        assert "no puede quedar vacío" in resultado.stderr


def test_rechaza_opciones_desconocidas_y_valores_que_parecen_opciones() -> None:
    desconocida = correr("--tablet-ip", IP_TABLET, "--core-ip", IP_CORE, "--tablet-mac", MAC_TABLET, "--force")
    assert desconocida.returncode != 0
    assert "argumento desconocido" in desconocida.stderr

    sin_valor = correr("--tablet-ip", "--core-ip", IP_CORE, "--tablet-mac", MAC_TABLET)
    assert sin_valor.returncode != 0
    assert "no acepta" in sin_valor.stderr


def test_falla_si_la_plantilla_conserva_marcadores(tmp_path: Path) -> None:
    plantilla = tmp_path / "core-port.nft"
    texto = PLANTILLA.read_text()
    texto = texto.replace("<MAC_DE_LA_TABLET>", "<OTRO_MARCADOR>")
    texto += "    ip saddr <IP_DE_LA_TABLET> accept\n"
    plantilla.write_text(texto)

    resultado = correr(*valores(), env={"NUCLEO_NFT": str(plantilla)})
    assert resultado.returncode != 0
    assert "marcadores" in resultado.stderr
    assert "OTRO_MARCADOR" in resultado.stderr
    assert "simulación" not in resultado.stdout


@pytest.mark.parametrize(
    "sentencia",
    [
        "flush ruleset",
        "flush table ip filter",
        "delete table inet otra",
        "destroy table inet otra",
        "table ip filter",
        'include "otro.nft"',
        "define otro = 1",
        "add table inet nucleo",
        "insert rule inet nucleo input",
        "table inet nucleo; flush ruleset",
        "table inet nucleo; delete table ip filter",
    ],
)
def test_rechaza_sentencias_de_nivel_superior_ajenas(tmp_path: Path, sentencia: str) -> None:
    plantilla = tmp_path / "core-port.nft"
    plantilla.write_text(PLANTILLA.read_text() + "\n" + sentencia + "\n")
    resultado = correr(*valores(), env={"NUCLEO_NFT": str(plantilla)})
    assert resultado.returncode != 0
    assert "sentencia de nivel superior no permitida" in resultado.stderr
    assert "simulación" not in resultado.stdout


def _validar_plantilla(texto: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [
            shutil.which("bash") or "bash",
            "-c",
            '. "$1"; validar_plantilla_segura "$2"',
            "_",
            str(SCRIPT),
            texto,
        ],
        capture_output=True,
        text=True,
        timeout=30,
    )


@pytest.mark.parametrize("sentencia", ["include", "define", "redefine", "undefine"])
def test_rechaza_sentencias_prohibidas_dentro_de_un_bloque(sentencia: str) -> None:
    texto = (
        "table inet nucleo {\n"
        "chain input {\n"
        f'  {sentencia} "otro.nft"\n'
        "  iif \"lo\" accept\n"
        "}\n"
        "}\n"
    )
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "sentencia no permitida dentro de un bloque" in resultado.stderr


def test_acepta_sentencias_prohibidas_dentro_de_comentarios_y_cadenas() -> None:
    texto = (
        "table inet nucleo {\n"
        '# include "otro.nft" { define x = 1\n'
        "chain input {\n"
        '  iif "lo; include otro define y" accept\n'
        "}\n"
        "}\n"
    )
    resultado = _validar_plantilla(texto)
    assert resultado.returncode == 0, resultado.stderr


def test_la_barra_invertida_no_escapa_la_comilla_de_cierre() -> None:
    texto = (
        "table inet nucleo {\n"
        "chain input {\n"
        '  iif "lo\\" accept\n'
        '  include "otro.nft"\n'
        "}\n"
        "}\n"
    )
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "sentencia no permitida dentro de un bloque" in resultado.stderr


def test_falla_si_queda_una_comilla_abierta() -> None:
    texto = 'table inet nucleo {\nchain input {\n  iif "lo accept\n}\n}\n'
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "comilla" in resultado.stderr


def test_falla_si_queda_una_llave_abierta() -> None:
    texto = 'table inet nucleo {\nchain input {\n  iif "lo" accept\n'
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "llave" in resultado.stderr


def test_falla_si_sobra_una_llave_de_cierre() -> None:
    texto = 'table inet nucleo\n}\n'
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "llave de cierre" in resultado.stderr


def test_rechaza_nucleo_nft_en_una_instalacion_real(tmp_path: Path) -> None:
    if os.geteuid() == 0:
        pytest.skip("como root no se usa esta ruta")
    bin_dir = _ip_falsa(tmp_path, IP_CORE)
    registro = tmp_path / "sudo.log"
    _ejecutable(
        bin_dir / "sudo",
        """#!/bin/sh
printf '%s\\n' "$@" > "$SUDO_LOG"
exit 0
""",
    )
    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    entorno["SUDO_LOG"] = str(registro)
    entorno["IP_ADDRS"] = str(tmp_path / "direcciones.txt")
    entorno["NUCLEO_NFT"] = str(PLANTILLA)
    resultado = correr(*valores(extra=()), env=entorno)
    assert resultado.returncode != 0
    assert "NUCLEO_NFT" in resultado.stderr
    assert "instalación real" in resultado.stderr
    assert not registro.exists(), registro.read_text() if registro.exists() else ""


def test_la_unidad_no_borra_reglas_ni_toca_otras_tablas() -> None:
    texto = UNIDAD.read_text()
    assert "flush ruleset" not in texto
    assert "flush table" not in texto
    assert "ExecStop" not in texto
    assert "ExecReload" not in texto
    assert "nftables.conf" not in texto
    assert "inet nucleo" not in texto


def test_la_unidad_sigue_el_orden_de_nftables_service() -> None:
    texto = UNIDAD.read_text()
    for linea in (
        "After=nftables.service",
        "Wants=network-pre.target",
        "Before=network-pre.target shutdown.target",
        "Conflicts=shutdown.target",
        "DefaultDependencies=no",
        "Type=oneshot",
        "RemainAfterExit=yes",
        "TimeoutStartSec=30s",
        "ExecStart=/usr/sbin/nft -f /etc/nucleo/firewall.nft",
        "WantedBy=sysinit.target",
    ):
        assert linea in texto, linea


def test_la_unidad_no_crea_un_ciclo_con_sysinit() -> None:
    texto = UNIDAD.read_text()
    assert "After=sysinit.target" not in texto
    assert "Before=sysinit.target" not in texto


def test_la_unidad_no_adelanta_red_ni_docker() -> None:
    texto = UNIDAD.read_text()
    assert "network-online.target" not in texto
    assert "docker.service" not in texto


def test_la_plantilla_solo_declara_la_tabla_nucleo() -> None:
    texto = PLANTILLA.read_text()
    tablas = [linea for linea in texto.splitlines() if linea.startswith("table ")]
    assert tablas == ["table inet nucleo", "table inet nucleo {"]
    assert "flush ruleset" not in texto


def test_la_plantilla_no_lleva_datos_reales() -> None:
    texto = PLANTILLA.read_text()
    assert "<IP_DE_LA_TABLET>" in texto
    assert "<IP_LAN_DE_CORE>" in texto
    assert "<MAC_DE_LA_TABLET>" in texto
    for prohibido in ("192.168.", "10.0.", "172.16.", "6e:f8:", "nucleo-config"):
        assert prohibido not in texto


def test_pide_sudo_con_la_ruta_absoluta_y_los_argumentos(tmp_path: Path) -> None:
    if os.geteuid() == 0:
        pytest.skip("como root no se pide sudo")

    bin_dir = _ip_falsa(tmp_path, IP_CORE)
    registro = tmp_path / "sudo.log"
    _ejecutable(
        bin_dir / "sudo",
        """#!/bin/sh
if [ "$1" = "--" ]; then shift; fi
printf '%s\\n' "$@" > "$SUDO_LOG"
exit 0
""",
    )

    relativa = SCRIPT.relative_to(CORE.parent)
    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    entorno["SUDO_LOG"] = str(registro)
    entorno["IP_ADDRS"] = str(tmp_path / "direcciones.txt")
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", str(relativa), *valores(extra=())],
        cwd=CORE.parent,
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )

    assert resultado.returncode == 0, resultado.stderr
    assert registro.exists(), resultado.stderr
    lineas = registro.read_text().splitlines()
    assert lineas == [
        str(SCRIPT.resolve()),
        "--tablet-ip",
        IP_TABLET,
        "--core-ip",
        IP_CORE,
        "--tablet-mac",
        MAC_TABLET,
    ]


def test_sudo_conserva_el_binario(tmp_path: Path) -> None:
    if os.geteuid() == 0:
        pytest.skip("como root no se pide sudo")

    bin_dir = _ip_falsa(tmp_path, IP_CORE)
    registro = tmp_path / "sudo.log"
    _ejecutable(
        bin_dir / "sudo",
        """#!/bin/sh
if [ "$1" = "--" ]; then shift; fi
printf '%s\\n' "$@" > "$SUDO_LOG"
exit 0
""",
    )

    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    entorno["SUDO_LOG"] = str(registro)
    entorno["IP_ADDRS"] = str(tmp_path / "direcciones.txt")
    entorno["NFT_BIN"] = "/usr/sbin/nft"
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", str(SCRIPT), *valores(extra=())],
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )

    assert resultado.returncode == 0, resultado.stderr
    lineas = registro.read_text().splitlines()
    assert lineas[0] == "env", lineas
    assert "NFT_BIN=/usr/sbin/nft" in lineas
    assert str(SCRIPT.resolve()) in lineas


def test_origen_del_script_no_ejecuta_el_instalador(tmp_path: Path) -> None:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    _ejecutable(bin_dir / "sudo", "#!/bin/sh\nexit 99\n")
    puente = tmp_path / "puente.sh"
    puente.write_text(
        f"""#!/usr/bin/env bash
. "{SCRIPT}"
declare -F restaurar
declare -F limpiar
declare -F normalizar_listado
"""
    )
    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", str(puente)],
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "restaurar" in resultado.stdout
    assert "limpiar" in resultado.stdout


def test_la_raiz_de_pruebas_se_rechaza_como_root() -> None:
    puente = (
        f'. "{SCRIPT}"\n'
        "if es_root 0; then echo root; else echo no-root; fi\n"
    )
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", "-c", puente],
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert resultado.returncode == 0, resultado.stderr
    assert resultado.stdout.strip() == "root"


def test_es_root_simula_root_pero_no_lo_quita() -> None:
    puente = (
        f'. "{SCRIPT}"\n'
        "if ((EUID == 0)); then\n"
        "  NUCLEO_UID_SIMULADO=1000 es_root && echo sigue-root || echo quito-root\n"
        "else\n"
        "  NUCLEO_UID_SIMULADO=0 es_root && echo simula-root || echo no-simula-root\n"
        "  NUCLEO_UID_SIMULADO=1000 es_root && echo falso-root || echo no-falso-root\n"
        "fi\n"
    )
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", "-c", puente],
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert resultado.returncode == 0, resultado.stderr
    lineas = resultado.stdout.split()
    if os.geteuid() == 0:
        assert "sigue-root" in lineas
    else:
        assert "simula-root" in lineas
        assert "no-falso-root" in lineas


@pytest.mark.parametrize(
    ("vieja", "nueva"),
    [
        ("JARVIS_CORE_RAIZ", "NUCLEO_RAIZ"),
        ("JARVIS_CORE_NFT", "NUCLEO_NFT"),
        ("JARVIS_CORE_UID_SIMULADO", "NUCLEO_UID_SIMULADO"),
    ],
)
def test_variables_viejas_fallan_antes_de_sudo_o_comandos(
    tmp_path: Path, vieja: str, nueva: str
) -> None:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    registro = tmp_path / "comandos.log"
    for nombre in ("sudo", "systemctl", "nft", "ip"):
        _ejecutable(
            bin_dir / nombre,
            f"""#!/bin/sh
printf '%s %s\\n' "{nombre}" "$*" >> "{registro}"
exit 99
""",
        )
    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    entorno[vieja] = "1"

    resultado = correr(*valores(extra=()), env=entorno)
    assert resultado.returncode != 0
    assert vieja in resultado.stderr
    assert nueva in resultado.stderr
    assert not registro.exists()


def test_la_instalacion_rechaza_la_raiz_de_pruebas_si_simula_root(tmp_path: Path) -> None:
    resultado = correr(
        env={
            "NUCLEO_RAIZ": str(tmp_path),
            "NUCLEO_UID_SIMULADO": "0",
        }
    )
    assert resultado.returncode != 0
    assert "no se puede usar como root" in resultado.stderr


NFT_FALSO = """#!/bin/sh
log=${NFT_LOG:?}
printf '%s\\n' "$*" >> "$log"
dir=${NFT_DIR:?}
estado="$dir/estado"
vieja="$dir/vieja"
[ -f "$estado" ] || printf 'ausente\\n' > "$estado"
[ -f "$vieja" ] || printf 'ausente\\n' > "$vieja"
registrar() { printf '%s|%s\\n' "$*" "$(cat "$estado" 2>/dev/null)" >> "${NFT_ESTADO_LOG:?}"; }
bloquear() {
  [ -n "${NFT_BLOQUEO_MARCA:-}" ] || return 0
  : > "$NFT_BLOQUEO_MARCA"
  if [ -n "${NFT_BLOQUEO_FIFO:-}" ]; then
    read -r _ < "$NFT_BLOQUEO_FIFO" || true
  fi
}
case "$1" in
  -c)
    registrar "$@"
    archivo=${3:-}
    if [ "${NFT_RECHAZA_PREVIA:-0}" = "1" ] &&
      grep -q 'delete table inet nucleo' "$archivo" 2>/dev/null; then
      exit 1
    fi
    exit 0
    ;;
  -f)
    archivo=$2
    if [ "${NFT_FALLA_CARGA_PREVIA:-0}" = "1" ] &&
      grep -q 'delete table inet nucleo' "$archivo" 2>/dev/null; then
      registrar "$@"
      exit 1
    fi
    n=$(cat "$dir/contador" 2>/dev/null || echo 0)
    n=$((n + 1))
    printf '%s\\n' "$n" > "$dir/contador"
    cp "$archivo" "$dir/carga-$n.nft"
    if grep -q 'delete table inet nucleo' "$archivo" 2>/dev/null; then
      if grep -q 'table inet nucleo {' "$archivo" 2>/dev/null; then
        cp "$archivo" "$dir/ultimo.nft"
        printf 'presente\\n' > "$estado"
      else
        rm -f "$dir/ultimo.nft"
        printf 'ausente\\n' > "$estado"
      fi
    else
      cp "$archivo" "$dir/ultimo.nft"
      printf 'presente\\n' > "$estado"
    fi
    registrar "$@"
    exit 0
    ;;
  delete)
    registrar "$@"
    [ "${NFT_FALLA_DELETE:-0}" = "1" ] && exit 1
    if [ "${4:-}" = "jarvis_core" ]; then
      [ "$(cat "$vieja" 2>/dev/null)" = "presente" ] || exit 1
      rm -f "$dir/vieja.nft"
      printf 'ausente\\n' > "$vieja"
      exit 0
    fi
    [ "$(cat "$estado" 2>/dev/null)" = "presente" ] || exit 1
    rm -f "$dir/ultimo.nft"
    printf 'ausente\\n' > "$estado"
    exit 0
    ;;
  list)
    if [ "${2:-}" = "tables" ]; then
      registrar "$@"
      [ "${NFT_FALLA_LIST_TABLES:-0}" = "1" ] && exit 1
      if [ "${NFT_FALLA_LIST_TABLES_EN_RETIRO:-0}" = "1" ] &&
        [ "$(cat "$estado" 2>/dev/null)" = "presente" ]; then
        exit 1
      fi
      [ "$(cat "$estado" 2>/dev/null)" = "presente" ] && printf 'table inet nucleo\\n'
      [ "$(cat "$vieja" 2>/dev/null)" = "presente" ] && printf 'table inet jarvis_core\\n'
      exit 0
    fi
    if [ "${2:-}" = "table" ]; then
      if [ "${4:-}" = "jarvis_core" ]; then
        registrar "$@"
        [ "$(cat "$vieja" 2>/dev/null)" = "presente" ] || exit 1
        if [ -n "${NFT_LISTA_VIEJA:-}" ]; then
          cat "$NFT_LISTA_VIEJA"
        else
          cat "$dir/vieja.nft"
        fi
        exit 0
      fi
      n=$(cat "$dir/listas" 2>/dev/null || echo 0)
      n=$((n + 1))
      printf '%s\\n' "$n" > "$dir/listas"
      registrar "$@"
      [ "${NFT_FALLA_LIST_TABLE:-0}" = "1" ] && exit 1
      if [ -n "${NFT_BLOQUEO_LISTA:-}" ] && [ "$n" = "${NFT_BLOQUEO_LISTA}" ]; then
        bloquear
      fi
      [ "$(cat "$estado" 2>/dev/null)" = "presente" ] || exit 1
      if [ "$n" -ge 2 ] && [ -n "${NFT_LISTA_SEGUNDA:-}" ]; then
        cat "$NFT_LISTA_SEGUNDA"
        exit 0
      fi
      if [ -n "${NFT_LISTA:-}" ]; then
        cat "$NFT_LISTA"
      else
        cat "$dir/ultimo.nft"
      fi
      exit 0
    fi
    ;;
esac
registrar "$@"
exit 0
"""

SYSTEMCTL_FALSO = """#!/bin/sh
printf '%s\\n' "$*" >> "$SYSTEMCTL_LOG"
dir=${SYSTEMCTL_ESTADO_DIR:?}
if [ "${2:-}" = "--quiet" ]; then
  servicio=${3:-}
else
  servicio=${2:-}
fi
if [ "$servicio" = "jarvis-core-firewall.service" ]; then
  h="$dir/habilitada_vieja"
  a="$dir/activa_vieja"
  unidad=${SYSTEMCTL_UNIDAD_VIEJA:-}
  [ -f "$h" ] || printf '%s\\n' "${SYSTEMCTL_HABILITADA_VIEJA_INICIAL:-0}" > "$h"
  [ -f "$a" ] || printf '%s\\n' "${SYSTEMCTL_ACTIVA_VIEJA_INICIAL:-0}" > "$a"
else
  h="$dir/habilitada"
  a="$dir/activa"
  unidad=${SYSTEMCTL_UNIDAD:-}
  [ -f "$h" ] || printf '%s\\n' "${SYSTEMCTL_HABILITADA_INICIAL:-0}" > "$h"
  [ -f "$a" ] || printf '%s\\n' "${SYSTEMCTL_ACTIVA_INICIAL:-0}" > "$a"
fi
bloquear() {
  [ "${SYSTEMCTL_BLOQUEO_ACCION:-}" = "$1" ] || return 0
  : > "${SYSTEMCTL_BLOQUEO_MARCA:?}"
  if [ -n "${SYSTEMCTL_BLOQUEO_FIFO:-}" ]; then
    read -r _ < "$SYSTEMCTL_BLOQUEO_FIFO" || true
  fi
}
existe_unidad() {
  [ -z "$unidad" ] || [ -e "$unidad" ]
}
case "$1" in
  is-enabled)
    [ "$(cat "$h")" = "1" ] && exit 0
    exit 1
    ;;
  is-active)
    [ "$(cat "$a")" = "1" ] && exit 0
    exit 1
    ;;
  enable)
    printf '1\\n' > "$h"
    ;;
  disable)
    existe_unidad || exit 1
    [ "${SYSTEMCTL_FALLA_AL_DESHABILITAR:-0}" = "1" ] && exit 1
    printf '0\\n' > "$h"
    ;;
  stop)
    existe_unidad || exit 1
    bloquear stop
    [ "${SYSTEMCTL_FALLA_AL_DETENER:-0}" = "1" ] && exit 1
    printf '0\\n' > "$a"
    ;;
  start|restart)
    existe_unidad || exit 1
    bloquear "$1"
    sleep "${SYSTEMCTL_DORMIR:-0}"
    if [ "${SYSTEMCTL_FALLA_AL_ARRANCAR:-0}" = "1" ]; then
      exit 1
    fi
    if [ "$servicio" != "jarvis-core-firewall.service" ] &&
      [ -n "${SYSTEMCTL_NFT:-}" ] && [ -f "$SYSTEMCTL_NFT" ]; then
      "$NFT_BIN" -f "$SYSTEMCTL_NFT" || exit 1
    fi
    if [ "${SYSTEMCTL_FALLA_DESPUES_DE_CARGAR:-0}" = "1" ]; then
      exit 1
    fi
    printf '1\\n' > "$a"
    ;;
esac
exit 0
"""


def _instalar(
    tmp_path: Path,
    argumentos: tuple[str, ...] = (
        "--tablet-ip",
        IP_TABLET_B4,
        "--core-ip",
        IP_CORE,
        "--tablet-mac",
        MAC_TABLET_B4,
    ),
    *,
    viva: str | None = None,
    vieja: str | None = None,
    lista: str | None = None,
    lista_segunda: str | None = None,
    archivo_previo: str | None = None,
    unidad_previa: str | None = None,
    unidad_vieja_previa: str | None = None,
    bak_previo: str | None = None,
    activa: int = 0,
    habilitada: int = 0,
    vieja_activa: int = 0,
    vieja_habilitada: int = 0,
    falla_arranque: int = 0,
    falla_list_tables: int = 0,
    falla_list_tables_en_retiro: int = 0,
    falla_list_table: int = 0,
    rechaza_previa: int = 0,
    dormir: int = 0,
    direccion_local: str = IP_CORE,
    sync_observa: Path | None = None,
    sync_salida: int = 0,
    modo_nft: int | None = None,
    modo_unidad: int | None = None,
    modo_bak: int | None = None,
    registro_respaldo: Path | None = None,
    falla_mktemp: int = 0,
    falla_install_unidad: int = 0,
    falla_chmod_temporal: int = 0,
    falla_mv: int = 0,
    falla_carga_previa: int = 0,
    falla_delete: int = 0,
    falla_despues_de_cargar: int = 0,
    falla_detener_vieja: int = 0,
    falla_deshabilitar_vieja: int = 0,
    script: Path = SCRIPT,
):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    nft_dir = tmp_path / "nft"
    nft_dir.mkdir()
    systemctl_dir = tmp_path / "systemctl"
    systemctl_dir.mkdir()
    _ejecutable(bin_dir / "nft", NFT_FALSO)
    _ejecutable(bin_dir / "systemctl", SYSTEMCTL_FALSO)
    _ejecutable(bin_dir / "sudo", "#!/bin/sh\nexit 99\n")
    real_mktemp = shutil.which("mktemp")
    assert real_mktemp
    _ejecutable(
        bin_dir / "mktemp",
        f"""#!/bin/sh
case "$*" in
  */.firewall.nft.*)
    [ "${{FALLA_MKTEMP:-0}}" = "1" ] && exit 1
    ;;
esac
if [ "$1" = "-d" ]; then
  destino=$("{real_mktemp}" "$@") || exit $?
  [ -n "${{MKTEMP_LOG:-}}" ] && printf '%s\\n' "$destino" >> "$MKTEMP_LOG"
  printf '%s\\n' "$destino"
  exit 0
fi
exec "{real_mktemp}" "$@"
""",
    )
    real_install = shutil.which("install")
    assert real_install
    _ejecutable(
        bin_dir / "install",
        f"""#!/bin/sh
if [ "$1" = "-m" ] && [ "$2" = "0644" ] && [ "${{FALLA_INSTALL_UNIDAD:-0}}" = "1" ]; then
  exit 1
fi
exec "{real_install}" "$@"
""",
    )
    real_chmod = shutil.which("chmod")
    assert real_chmod
    _ejecutable(
        bin_dir / "chmod",
        f"""#!/bin/sh
case "$2" in
  */.firewall.nft.*)
    [ "${{FALLA_CHMOD_TEMPORAL:-0}}" = "1" ] && exit 1
    ;;
esac
exec "{real_chmod}" "$@"
""",
    )
    real_mv = shutil.which("mv")
    assert real_mv
    _ejecutable(
        bin_dir / "mv",
        f"""#!/bin/sh
case "$2" in
  */.firewall.nft.*)
    [ "${{FALLA_MV:-0}}" = "1" ] && exit 1
    ;;
esac
exec "{real_mv}" "$@"
""",
    )
    if sync_observa is not None:
        _ejecutable(
            bin_dir / "sync",
            """#!/bin/sh
cp "$SYNC_ARCHIVO" "$SYNC_OBSERVA"
exit "${SYNC_SALIDA:-0}"
""",
        )
    direccionario = tmp_path / "direcciones.txt"
    direccionario.write_text(f"2: eth0    inet {direccion_local}/24 brd 192.0.2.255 scope global eth0\n")
    _ejecutable(bin_dir / "ip", "#!/bin/sh\ncat \"$IP_ADDRS\"\n")

    estado = nft_dir / "estado"
    if viva is not None:
        estado.write_text("presente\n")
        (nft_dir / "ultimo.nft").write_text(viva)
    else:
        estado.write_text("ausente\n")
    if vieja is not None:
        (nft_dir / "vieja").write_text("presente\n")
        (nft_dir / "vieja.nft").write_text(vieja)
    else:
        (nft_dir / "vieja").write_text("ausente\n")

    if lista is not None:
        (tmp_path / "lista.nft").write_text(lista)
    if lista_segunda is not None:
        (tmp_path / "lista-segunda.nft").write_text(lista_segunda)

    raiz = tmp_path / "raiz"
    etc_nft = raiz / "etc" / "nucleo"
    etc_systemd = raiz / "etc" / "systemd" / "system"
    if archivo_previo is not None:
        etc_nft.mkdir(parents=True, exist_ok=True)
        (etc_nft / "firewall.nft").write_text(archivo_previo)
        if modo_nft is not None:
            (etc_nft / "firewall.nft").chmod(modo_nft)
    if bak_previo is not None:
        etc_nft.mkdir(parents=True, exist_ok=True)
        (etc_nft / "firewall.nft.bak").write_text(bak_previo)
        if modo_bak is not None:
            (etc_nft / "firewall.nft.bak").chmod(modo_bak)
    if unidad_previa is not None:
        etc_systemd.mkdir(parents=True, exist_ok=True)
        (etc_systemd / "nucleo-firewall.service").write_text(unidad_previa)
        if modo_unidad is not None:
            (etc_systemd / "nucleo-firewall.service").chmod(modo_unidad)
    if unidad_vieja_previa is not None:
        etc_systemd.mkdir(parents=True, exist_ok=True)
        (etc_systemd / "jarvis-core-firewall.service").write_text(unidad_vieja_previa)
        (systemctl_dir / "habilitada_vieja").write_text(f"{vieja_habilitada}\n")
        (systemctl_dir / "activa_vieja").write_text(f"{vieja_activa}\n")

    nft_log = tmp_path / "nft.log"
    estado_log = tmp_path / "nft-estado.log"
    systemctl_log = tmp_path / "systemctl.log"
    sudo_log = tmp_path / "sudo.log"
    entorno = os.environ.copy()
    entorno.update(
        {
            "PATH": f"{bin_dir}:{entorno['PATH']}",
            "MKTEMP_LOG": str(registro_respaldo) if registro_respaldo is not None else "",
            "NUCLEO_RAIZ": str(raiz),
            "NFT_BIN": str(bin_dir / "nft"),
            "NFT_LOG": str(nft_log),
            "NFT_ESTADO": str(estado),
            "NFT_ESTADO_LOG": str(estado_log),
            "NFT_DIR": str(nft_dir),
            "NFT_FALLA_LIST_TABLES": str(falla_list_tables),
            "NFT_FALLA_LIST_TABLES_EN_RETIRO": str(falla_list_tables_en_retiro),
            "NFT_FALLA_LIST_TABLE": str(falla_list_table),
            "NFT_RECHAZA_PREVIA": str(rechaza_previa),
            "NFT_FALLA_CARGA_PREVIA": str(falla_carga_previa),
            "NFT_FALLA_DELETE": str(falla_delete),
            "SYSTEMCTL_LOG": str(systemctl_log),
            "SYSTEMCTL_ESTADO_DIR": str(systemctl_dir),
            "SYSTEMCTL_HABILITADA_INICIAL": str(habilitada),
            "SYSTEMCTL_ACTIVA_INICIAL": str(activa),
            "SYSTEMCTL_HABILITADA_VIEJA_INICIAL": str(vieja_habilitada),
            "SYSTEMCTL_ACTIVA_VIEJA_INICIAL": str(vieja_activa),
            "SYSTEMCTL_UNIDAD_VIEJA": str(etc_systemd / "jarvis-core-firewall.service"),
            "SYSTEMCTL_FALLA_AL_ARRANCAR": str(falla_arranque),
            "SYSTEMCTL_FALLA_DESPUES_DE_CARGAR": str(falla_despues_de_cargar),
            "SYSTEMCTL_FALLA_AL_DETENER": str(falla_detener_vieja),
            "SYSTEMCTL_FALLA_AL_DESHABILITAR": str(falla_deshabilitar_vieja),
            "SYSTEMCTL_DORMIR": str(dormir),
            "SYSTEMCTL_NFT": str(etc_nft / "firewall.nft"),
            "SYSTEMCTL_UNIDAD": str(etc_systemd / "nucleo-firewall.service"),
            "IP_ADDRS": str(direccionario),
            "SUDO_LOG": str(sudo_log),
            "SYNC_ARCHIVO": str(etc_nft / "firewall.nft"),
            "SYNC_OBSERVA": str(sync_observa) if sync_observa is not None else "",
            "SYNC_SALIDA": str(sync_salida),
            "FALLA_MKTEMP": str(falla_mktemp),
            "FALLA_INSTALL_UNIDAD": str(falla_install_unidad),
            "FALLA_CHMOD_TEMPORAL": str(falla_chmod_temporal),
            "FALLA_MV": str(falla_mv),
            "NFT_LISTA": str(tmp_path / "lista.nft") if lista is not None else "",
            "NFT_LISTA_SEGUNDA": str(tmp_path / "lista-segunda.nft") if lista_segunda is not None else "",
        }
    )

    comando = [shutil.which("bash") or "bash", str(script), *argumentos]
    resultado = subprocess.run(
        comando,
        capture_output=True,
        text=True,
        timeout=60,
        env=entorno,
    )

    def leer(ruta: Path) -> list[str]:
        return ruta.read_text().splitlines() if ruta.exists() else []

    return {
        "resultado": resultado,
        "nft": leer(nft_log),
        "estado": leer(estado_log),
        "systemctl": leer(systemctl_log),
        "sudo": leer(sudo_log),
        "habilitada": leer(systemctl_dir / "habilitada"),
        "activa": leer(systemctl_dir / "activa"),
        "habilitada_vieja": leer(systemctl_dir / "habilitada_vieja"),
        "activa_vieja": leer(systemctl_dir / "activa_vieja"),
        "raiz": raiz,
        "destino_nft": etc_nft / "firewall.nft",
        "destino_unidad": etc_systemd / "nucleo-firewall.service",
        "destino_unidad_vieja": etc_systemd / "jarvis-core-firewall.service",
        "nft_dir": nft_dir,
        "systemctl_dir": systemctl_dir,
        "tmp": tmp_path,
        "comando": comando,
        "entorno": entorno,
        "systemctl_log": systemctl_log,
    }


def test_instalacion_real_manual_sin_archivo_previo(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4)
    resultado = datos["resultado"]
    assert resultado.returncode == 0, resultado.stderr

    assert datos["destino_nft"].exists()
    assert (datos["destino_nft"].stat().st_mode & 0o777) == 0o644
    respaldos = list((datos["raiz"] / "etc" / "nucleo").glob("tabla-previa-*.nft"))
    assert len(respaldos) == 1
    assert (respaldos[0].stat().st_mode & 0o777) == 0o600
    assert respaldos[0].read_text() == LISTA_B4

    assert not any(linea.endswith("|ausente") for linea in datos["estado"]), datos["estado"]
    assert any(linea.startswith("-c -f") for linea in datos["nft"]), datos["nft"]
    assert any(linea.startswith("enable ") or " enable " in linea for linea in datos["systemctl"])
    assert any(linea.startswith("start ") for linea in datos["systemctl"])
    assert datos["sudo"] == []
    assert not list((datos["raiz"] / "etc" / "nucleo").glob(".firewall.nft.*"))


def test_migracion_carga_la_tabla_nueva_antes_de_retirar_la_vieja(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=None,
        vieja=LISTA_MANUAL,
        unidad_vieja_previa=UNIDAD_VIEJA,
        vieja_activa=1,
        vieja_habilitada=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode == 0, resultado.stderr
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "ausente"
    assert datos["destino_nft"].exists()
    assert datos["destino_unidad"].exists()
    assert not datos["destino_unidad_vieja"].exists()
    assert datos["habilitada"] == ["1"]
    assert datos["activa"] == ["1"]
    assert datos["habilitada_vieja"] == ["0"]
    assert datos["activa_vieja"] == ["0"]
    assert any(linea == "stop jarvis-core-firewall.service" for linea in datos["systemctl"]), datos["systemctl"]
    assert any(linea == "disable jarvis-core-firewall.service" for linea in datos["systemctl"]), datos["systemctl"]
    cargas = [
        indice
        for indice, linea in enumerate(datos["nft"])
        if linea.startswith("-f ") and str(datos["destino_nft"]) in linea
    ]
    assert cargas, datos["nft"]
    borrado_viejo = datos["nft"].index("delete table inet jarvis_core")
    assert cargas[0] < borrado_viejo, datos["nft"]


def test_migracion_si_falla_el_arranque_no_toca_la_instalacion_vieja(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=None,
        vieja=LISTA_MANUAL,
        unidad_vieja_previa=UNIDAD_VIEJA,
        vieja_activa=1,
        vieja_habilitada=1,
        falla_arranque=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "presente"
    assert not any("jarvis_core" in linea for linea in datos["nft"]), datos["nft"]
    assert datos["destino_unidad_vieja"].read_text() == UNIDAD_VIEJA
    assert datos["habilitada_vieja"] == ["1"]
    assert datos["activa_vieja"] == ["1"]
    assert not datos["destino_nft"].exists()
    assert not datos["destino_unidad"].exists()


def test_migracion_retira_la_tabla_vieja_si_solo_estaba_cargada_a_mano(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=None, vieja=LISTA_MANUAL)
    resultado = datos["resultado"]
    assert resultado.returncode == 0, resultado.stderr
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "ausente"
    assert any(linea == "delete table inet jarvis_core" for linea in datos["nft"]), datos["nft"]


@pytest.mark.parametrize(
    ("opcion", "variable"),
    [
        ("falla_detener_vieja", "SYSTEMCTL_FALLA_AL_DETENER"),
        ("falla_deshabilitar_vieja", "SYSTEMCTL_FALLA_AL_DESHABILITAR"),
    ],
)
def test_migracion_si_falla_detener_o_deshabilitar_la_vieja_no_dice_listo_y_se_puede_repetir(
    tmp_path: Path, opcion: str, variable: str
) -> None:
    datos = _instalar(
        tmp_path,
        viva=None,
        vieja=LISTA_MANUAL,
        unidad_vieja_previa=UNIDAD_VIEJA,
        vieja_activa=1,
        vieja_habilitada=1,
        **{opcion: 1},
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "listo" not in resultado.stdout
    assert "no pude " in resultado.stderr
    assert datos["destino_unidad_vieja"].exists()
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "presente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"

    entorno = {**datos["entorno"], variable: "0"}
    reintento = subprocess.run(
        datos["comando"], capture_output=True, text=True, timeout=60, env=entorno
    )
    assert reintento.returncode == 0, reintento.stderr
    assert "listo" in reintento.stdout
    assert not datos["destino_unidad_vieja"].exists()
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "ausente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_migracion_si_falla_listar_tablas_en_el_retiro_no_dice_listo_y_se_puede_repetir(
    tmp_path: Path,
) -> None:
    datos = _instalar(
        tmp_path,
        viva=None,
        vieja=LISTA_MANUAL,
        unidad_vieja_previa=UNIDAD_VIEJA,
        vieja_activa=1,
        vieja_habilitada=1,
        falla_list_tables_en_retiro=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "listo" not in resultado.stdout
    assert "no pude comprobar si sigue la tabla inet jarvis_core" in resultado.stderr
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "presente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"

    entorno = {**datos["entorno"], "NFT_FALLA_LIST_TABLES_EN_RETIRO": "0"}
    reintento = subprocess.run(
        datos["comando"], capture_output=True, text=True, timeout=60, env=entorno
    )
    assert reintento.returncode == 0, reintento.stderr
    assert "listo" in reintento.stdout
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "ausente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_migracion_si_falla_borrar_la_tabla_vieja_no_dice_listo_y_se_puede_repetir(
    tmp_path: Path,
) -> None:
    datos = _instalar(
        tmp_path,
        viva=None,
        vieja=LISTA_MANUAL,
        unidad_vieja_previa=UNIDAD_VIEJA,
        vieja_activa=1,
        vieja_habilitada=1,
        falla_delete=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "listo" not in resultado.stdout
    assert "no pude retirar la tabla inet jarvis_core" in resultado.stderr
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "presente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"
    assert not datos["destino_unidad_vieja"].exists()

    entorno = {**datos["entorno"], "NFT_FALLA_DELETE": "0"}
    reintento = subprocess.run(
        datos["comando"], capture_output=True, text=True, timeout=60, env=entorno
    )
    assert reintento.returncode == 0, reintento.stderr
    assert "listo" in reintento.stdout
    assert (datos["nft_dir"] / "vieja").read_text().strip() == "ausente"
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_compara_igual_el_listado_real_de_nftables_sin_datos_reales(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4)
    assert datos["resultado"].returncode == 0, datos["resultado"].stderr
    assert "listo" in datos["resultado"].stdout


def test_falla_si_se_intercambian_saddr_y_daddr(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4_INTERCAMBIADA)
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no coincide" in resultado.stderr or "comparación" in resultado.stderr


def test_falla_si_aparece_una_cadena_extra(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4_EXTRA)
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no coincide" in resultado.stderr or "comparación" in resultado.stderr


def test_falla_si_cambia_la_cadena_type(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4_TIPO)
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no coincide" in resultado.stderr or "comparación" in resultado.stderr


def test_falla_si_nft_no_puede_listar_las_tablas(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        falla_list_tables=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "listar" in resultado.stderr
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()
    assert not any(linea.startswith("-f ") for linea in datos["nft"]), datos["nft"]


def test_falla_si_nft_no_puede_listar_la_tabla_viva(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        falla_list_table=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "listar" in resultado.stderr
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_avisa_si_no_puede_restaurar_la_tabla_previa(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        falla_despues_de_cargar=1,
        rechaza_previa=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "nft rechazó la tabla previa" in resultado.stderr
    respaldos = list((datos["raiz"] / "etc" / "nucleo").glob("tabla-previa-*.nft"))
    assert len(respaldos) == 1
    assert str(respaldos[0]) in resultado.stderr
    final = (datos["nft_dir"] / "ultimo.nft").read_text()
    assert IP_TABLET_B4 in final
    assert "192.0.2.44" not in final


def test_restaura_archivo_unidad_y_tabla_viva_si_falla_el_arranque(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        unidad_previa=UNIDAD_VIEJA,
        bak_previo="# bak anterior\n",
        falla_despues_de_cargar=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert datos["destino_unidad"].read_text() == UNIDAD_VIEJA
    assert (datos["destino_nft"].parent / "firewall.nft.bak").read_text() == "# bak anterior\n"
    assert datos["habilitada"] == ["0"], datos["systemctl"]
    assert datos["activa"] == ["0"], datos["systemctl"]
    assert sum(linea == "daemon-reload" for linea in datos["systemctl"]) >= 2, datos["systemctl"]
    assert any(linea == "stop nucleo-firewall.service" for linea in datos["systemctl"])
    assert resultado.stderr.count("restauro lo anterior") == 1
    assert not any(linea.startswith("delete table") for linea in datos["nft"]), datos["nft"]
    cargas = list(datos["nft_dir"].glob("carga-*.nft"))
    assert cargas
    restauraciones = [
        carga for carga in cargas
        if "delete table inet nucleo" in carga.read_text() and "192.0.2.44" in carga.read_text()
    ]
    assert restauraciones, [carga.read_text() for carga in cargas]
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_si_no_habia_tabla_la_deja_ausente_al_restaurar(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=None, lista=LISTA_B4_EXTRA)
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no coincide" in resultado.stderr or "comparación" in resultado.stderr
    assert (datos["nft_dir"] / "estado").read_text().strip() == "ausente"
    assert not (datos["nft_dir"] / "ultimo.nft").exists()


def test_restaura_modo_y_duenio_de_lo_anterior(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        unidad_previa=UNIDAD_VIEJA,
        bak_previo="# bak anterior\n",
        falla_arranque=1,
        modo_nft=0o600,
        modo_unidad=0o640,
        modo_bak=0o600,
        registro_respaldo=tmp_path / "respaldo.log",
    )
    assert datos["resultado"].returncode != 0
    for ruta, modo in (
        (datos["destino_nft"], 0o600),
        (datos["destino_unidad"], 0o640),
        (datos["destino_nft"].parent / "firewall.nft.bak", 0o600),
    ):
        assert (ruta.stat().st_mode & 0o777) == modo, (ruta, oct(ruta.stat().st_mode))
        assert ruta.stat().st_uid == os.geteuid()
        assert ruta.stat().st_gid == os.getegid()
    respaldo = Path((tmp_path / "respaldo.log").read_text().strip())
    assert not respaldo.exists()


def test_conserva_el_respaldo_y_avisa_si_no_puede_restaurar(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        falla_despues_de_cargar=1,
        rechaza_previa=1,
        registro_respaldo=tmp_path / "respaldo.log",
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no pude restaurar todo" in resultado.stderr
    assert "la tabla viva anterior" in resultado.stderr
    respaldo = Path(resultado.stderr.split("conservo el respaldo en ", 1)[1].splitlines()[0].strip())
    assert respaldo.is_dir()
    assert list(respaldo.iterdir())
    assert Path((tmp_path / "respaldo.log").read_text().strip()) == respaldo
    shutil.rmtree(respaldo)


def _cerrar_stderr() -> None:
    os.close(2)


def test_aviso_de_restauracion_fallida_no_falla_con_stderr_cerrado() -> None:
    puente = (
        f'. "{SCRIPT}"\n'
        'BACKUP_DIR=/tmp/respaldo-de-prueba\n'
        'RESTAURACION_FALLOS="algo"\n'
        "CONSERVAR_RESPALDO=1\n"
        "anunciar_restauracion_fallida\n"
        "echo SIGUE\n"
    )
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", "-c", puente],
        stdout=subprocess.PIPE,
        stderr=None,
        text=True,
        timeout=30,
        preexec_fn=_cerrar_stderr,
    )
    assert resultado.returncode == 0, resultado.stdout
    assert "SIGUE" in resultado.stdout


def test_la_escritura_del_archivo_es_atomica(tmp_path: Path) -> None:
    observado = tmp_path / "observado.nft"
    datos = _instalar(
        tmp_path,
        viva=LISTA_B4,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        sync_observa=observado,
        sync_salida=1,
    )
    assert datos["resultado"].returncode != 0
    assert observado.read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert not list(datos["destino_nft"].parent.glob(".firewall.nft.*")), list(
        datos["destino_nft"].parent.glob(".firewall.nft.*")
    )


def test_restaura_la_tabla_que_estaba_viva_aunque_el_archivo_viejo_sea_otro(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        unidad_previa=UNIDAD_VIEJA,
        lista_segunda=LISTA_B4_EXTRA,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no coincide" in resultado.stderr or "comparación" in resultado.stderr
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    final = (datos["nft_dir"] / "ultimo.nft").read_text()
    assert "192.0.2.44" in final
    assert "192.0.2.44" not in datos["destino_nft"].read_text()
    assert not any(linea.startswith("delete table") for linea in datos["nft"])
    assert datos["activa"] == ["0"], datos["systemctl"]
    assert any(linea == "stop nucleo-firewall.service" for linea in datos["systemctl"])


def test_reinicia_si_la_unidad_ya_estaba_activa(tmp_path: Path) -> None:
    datos = _instalar(tmp_path, viva=LISTA_B4, lista=LISTA_B4, activa=1, habilitada=1)
    assert datos["resultado"].returncode == 0, datos["resultado"].stderr
    assert any(linea.startswith("restart ") for linea in datos["systemctl"]), datos["systemctl"]
    assert not any(linea.startswith("start ") for linea in datos["systemctl"])


def test_restaurar_mantiene_habilitado_un_servicio_que_ya_lo_estaba(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_B4,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        unidad_previa=UNIDAD_VIEJA,
        habilitada=1,
        lista_segunda=LISTA_B4_EXTRA,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert (datos["systemctl_dir"] / "habilitada").read_text().strip() == "1"
    assert not any(linea.startswith("disable ") for linea in datos["systemctl"]), datos["systemctl"]
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO


def test_restaurar_mantiene_activo_un_servicio_que_ya_lo_estaba(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_B4,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        unidad_previa=UNIDAD_VIEJA,
        activa=1,
        lista_segunda=LISTA_B4_EXTRA,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert (datos["systemctl_dir"] / "activa").read_text().strip() == "1"
    assert not any(linea.startswith("stop ") for linea in datos["systemctl"]), datos["systemctl"]
    assert any(linea.startswith("restart ") for linea in datos["systemctl"]), datos["systemctl"]
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO


def test_rechaza_una_ip_de_core_que_no_es_local(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_B4,
        lista=LISTA_B4,
        direccion_local="192.0.2.99",
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no está entre las direcciones locales" in resultado.stderr
    assert not datos["destino_nft"].exists()


def _esperar_archivo(ruta: Path, proceso: subprocess.Popen[str], limite: float = 10) -> None:
    fin = time.time() + limite
    while time.time() < fin:
        if ruta.exists():
            return
        if proceso.poll() is not None:
            salida, error = proceso.communicate()
            raise AssertionError(f"el proceso terminó antes de {ruta}: {proceso.returncode}\n{salida}\n{error}")
        time.sleep(0.01)
    raise AssertionError(f"no apareció {ruta}")


def _soltar(fifo: Path, limite: float = 10) -> None:
    fin = time.time() + limite
    while time.time() < fin:
        try:
            fd = os.open(fifo, os.O_WRONLY | os.O_NONBLOCK)
        except OSError:
            time.sleep(0.01)
            continue
        os.write(fd, b"\n")
        os.close(fd)
        return
    raise AssertionError(f"nadie lee {fifo}")


def _sigint_por_defecto() -> None:
    for senal in (signal.SIGHUP, signal.SIGINT, signal.SIGTERM, signal.SIGPIPE):
        signal.signal(senal, signal.SIG_DFL)


_GRUPOS_LANZADOS: list[tuple[int, subprocess.Popen[str]]] = []


def _registrar_grupo(proceso: subprocess.Popen[str]) -> None:
    _GRUPOS_LANZADOS.append((proceso.pid, proceso))


@pytest.fixture(autouse=True)
def _matar_grupos_de_prueba():
    yield
    while _GRUPOS_LANZADOS:
        pgid, proceso = _GRUPOS_LANZADOS.pop()
        try:
            os.killpg(pgid, signal.SIGKILL)
        except OSError:
            pass
        try:
            proceso.wait(timeout=10)
        except subprocess.TimeoutExpired:
            pass


def _lanzar(
    tmp_path: Path,
    *,
    viva: str | None = LISTA_B4,
    falla_arranque: int = 0,
    bloqueo_systemctl: str | None = None,
    bloqueo_lista: int | None = None,
    bloqueo_mktemp: bool = False,
    bloqueo_sync: bool = False,
    lista_segunda: str | None = None,
):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    nft_dir = tmp_path / "nft"
    nft_dir.mkdir()
    systemctl_dir = tmp_path / "systemctl"
    systemctl_dir.mkdir()
    _ejecutable(bin_dir / "nft", NFT_FALSO)
    _ejecutable(bin_dir / "systemctl", SYSTEMCTL_FALSO)
    _ejecutable(bin_dir / "ip", f"#!/bin/sh\nprintf '2: eth0    inet {IP_CORE}/24 brd 192.0.2.255 scope global eth0\\n'\n")
    estado = nft_dir / "estado"
    if viva is not None:
        estado.write_text("presente\n")
        (nft_dir / "ultimo.nft").write_text(viva)
    else:
        estado.write_text("ausente\n")
    if lista_segunda is not None:
        (tmp_path / "lista-segunda.nft").write_text(lista_segunda)

    marca = tmp_path / "barrera.listo"
    fifo = tmp_path / "barrera.fifo"
    if bloqueo_systemctl is not None or bloqueo_lista is not None or bloqueo_sync:
        os.mkfifo(fifo)

    entorno = os.environ.copy()
    entorno.update(
        {
            "PATH": f"{bin_dir}:{entorno['PATH']}",
            "NUCLEO_RAIZ": str(tmp_path / "raiz"),
            "NFT_BIN": str(bin_dir / "nft"),
            "NFT_LOG": str(tmp_path / "nft.log"),
            "NFT_ESTADO": str(estado),
            "NFT_ESTADO_LOG": str(tmp_path / "nft-estado.log"),
            "NFT_DIR": str(nft_dir),
            "SYSTEMCTL_LOG": str(tmp_path / "systemctl.log"),
            "SYSTEMCTL_ESTADO_DIR": str(systemctl_dir),
            "SYSTEMCTL_FALLA_AL_ARRANCAR": str(falla_arranque),
            "SYSTEMCTL_NFT": str(tmp_path / "raiz" / "etc" / "nucleo" / "firewall.nft"),
            "SYSTEMCTL_UNIDAD": str(tmp_path / "raiz" / "etc" / "systemd" / "system" / "nucleo-firewall.service"),
            "NFT_LISTA_SEGUNDA": str(tmp_path / "lista-segunda.nft") if lista_segunda is not None else "",
        }
    )
    if bloqueo_systemctl is not None:
        entorno.update(
            {
                "SYSTEMCTL_BLOQUEO_ACCION": bloqueo_systemctl,
                "SYSTEMCTL_BLOQUEO_MARCA": str(marca),
                "SYSTEMCTL_BLOQUEO_FIFO": str(fifo),
            }
        )
    if bloqueo_lista is not None:
        entorno.update(
            {
                "NFT_BLOQUEO_LISTA": str(bloqueo_lista),
                "NFT_BLOQUEO_MARCA": str(marca),
                "NFT_BLOQUEO_FIFO": str(fifo),
            }
        )
    if bloqueo_sync:
        _ejecutable(
            bin_dir / "sync",
            """#!/bin/sh
: > "$SYNC_MARCA"
read -r _ < "$SYNC_FIFO" || true
""",
        )
        entorno.update({"SYNC_MARCA": str(marca), "SYNC_FIFO": str(fifo)})
    if bloqueo_mktemp:
        real = shutil.which("mktemp")
        assert real
        _ejecutable(
            bin_dir / "mktemp",
            f"""#!/bin/sh
case "$*" in
  *".firewall.nft."*) : > "$CORTE_MARCA" ;;
esac
exec "{real}" "$@"
""",
        )
        entorno["CORTE_MARCA"] = str(marca)

    proceso = subprocess.Popen(
        [
            shutil.which("bash") or "bash",
            str(SCRIPT),
            "--tablet-ip",
            IP_TABLET_B4,
            "--core-ip",
            IP_CORE,
            "--tablet-mac",
            MAC_TABLET_B4,
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        env=entorno,
        start_new_session=True,
        preexec_fn=_sigint_por_defecto,
    )
    _registrar_grupo(proceso)
    return {
        "proceso": proceso,
        "marca": marca,
        "fifo": fifo,
        "raiz": tmp_path / "raiz",
        "nft_dir": nft_dir,
        "systemctl_dir": systemctl_dir,
    }


def _cerrar_tubos(proceso: subprocess.Popen[str]) -> None:
    assert proceso.stdout is not None and proceso.stderr is not None
    proceso.stdout.close()
    proceso.stderr.close()


@pytest.mark.parametrize("senal", [signal.SIGHUP, signal.SIGINT, signal.SIGTERM])
def test_ignora_senales_dobles_durante_la_restauracion(tmp_path: Path, senal: signal.Signals) -> None:
    datos = _lanzar(tmp_path, falla_arranque=1, bloqueo_systemctl="stop")
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    os.kill(proceso.pid, senal)
    os.kill(proceso.pid, senal)
    _soltar(datos["fifo"])
    salida, error = proceso.communicate(timeout=20)

    assert proceso.returncode != 0, (proceso.returncode, salida, error)
    assert error.count("restauro lo anterior") == 1, error
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert not (datos["raiz"] / "etc" / "systemd" / "system" / "nucleo-firewall.service").exists()
    assert (datos["systemctl_dir"] / "habilitada").read_text().strip() == "0"
    assert (datos["systemctl_dir"] / "activa").read_text().strip() == "0"
    assert "192.0.2.44" not in (datos["nft_dir"] / "ultimo.nft").read_text()


@pytest.mark.parametrize(
    ("senal", "codigo"),
    [(signal.SIGHUP, 129), (signal.SIGINT, 130), (signal.SIGTERM, 143)],
)
def test_termina_con_la_senal_y_restaura(tmp_path: Path, senal: signal.Signals, codigo: int) -> None:
    datos = _lanzar(tmp_path, bloqueo_systemctl="start")
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    grupo = os.getpgid(proceso.pid)
    os.killpg(grupo, senal)
    try:
        salida, error = proceso.communicate(timeout=20)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(grupo, signal.SIGKILL)
        except OSError:
            pass
        salida, error = proceso.communicate(timeout=10)
    assert proceso.returncode == codigo, (proceso.returncode, salida, error)
    assert error.count("restauro lo anterior") == 1, error
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert not (datos["raiz"] / "etc" / "systemd" / "system" / "nucleo-firewall.service").exists()
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_una_term_mientras_restaura_por_falla_de_arranque_no_la_corta(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, falla_arranque=1, bloqueo_systemctl="stop", viva=LISTA_MANUAL)
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    os.kill(proceso.pid, signal.SIGTERM)
    _soltar(datos["fifo"])
    salida, error = proceso.communicate(timeout=20)
    assert proceso.returncode != 0, (proceso.returncode, salida, error)
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()


def test_restaura_si_se_cortan_los_tubos_durante_la_escritura(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, bloqueo_mktemp=True)
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    _cerrar_tubos(proceso)
    proceso.wait(timeout=20)
    assert proceso.returncode == 141, proceso.returncode
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert not (datos["raiz"] / "etc" / "systemd" / "system" / "nucleo-firewall.service").exists()
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_restaura_si_se_cortan_los_tubos_antes_de_la_falla_de_arranque(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, falla_arranque=1, bloqueo_systemctl="start")
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    _cerrar_tubos(proceso)
    _soltar(datos["fifo"])
    proceso.wait(timeout=20)
    assert proceso.returncode != 0
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"
    assert "192.0.2.44" not in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_restaura_si_se_cortan_los_tubos_antes_de_la_comparacion(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, bloqueo_lista=2, lista_segunda=LISTA_B4_EXTRA)
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    _cerrar_tubos(proceso)
    _soltar(datos["fifo"])
    proceso.wait(timeout=20)
    assert proceso.returncode == 141, proceso.returncode
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert "192.0.2.44" not in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_una_rafaga_de_senales_no_aborta_la_restauracion(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, bloqueo_systemctl="start")
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    grupo = os.getpgid(proceso.pid)
    for _ in range(5000):
        try:
            os.killpg(grupo, signal.SIGTERM)
        except OSError:
            break
    salida, error = proceso.communicate(timeout=20)
    assert proceso.returncode == 143, (proceso.returncode, salida, error)
    assert error.count("restauro lo anterior") == 1, error
    assert not (datos["raiz"] / "etc" / "nucleo" / "firewall.nft").exists()
    assert not (datos["raiz"] / "etc" / "systemd" / "system" / "nucleo-firewall.service").exists()
    assert (datos["nft_dir"] / "estado").read_text().strip() == "presente"


def test_una_rafaga_mientras_restaura_por_error_no_la_corta(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, falla_arranque=1, bloqueo_systemctl="stop", viva=LISTA_MANUAL)
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    for _ in range(5000):
        try:
            os.kill(proceso.pid, signal.SIGTERM)
        except ProcessLookupError:
            break
    _soltar(datos["fifo"])
    salida, error = proceso.communicate(timeout=20)
    assert proceso.returncode != 0, (proceso.returncode, salida, error)
    assert error.count("restauro lo anterior") == 1, error
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_termina_con_143_y_restaura_una_sola_vez(tmp_path: Path) -> None:
    # La barrera detiene systemctl en un `read` del shell: sin hijos que la señal
    # de grupo pueda dejar vivos con los tubos abiertos.
    datos = _lanzar(tmp_path, bloqueo_systemctl="start")
    proceso, raiz = datos["proceso"], datos["raiz"]
    _esperar_archivo(datos["marca"], proceso, limite=60)
    os.killpg(proceso.pid, signal.SIGTERM)
    salida, error = proceso.communicate(timeout=60)

    assert proceso.returncode == 143, (proceso.returncode, salida, error)
    assert error.count("restauro lo anterior") == 1, error
    assert not (raiz / "etc" / "nucleo" / "firewall.nft").exists()
    assert not (raiz / "etc" / "systemd" / "system" / "nucleo-firewall.service").exists()


def _copia_instalador(tmp_path: Path, transform) -> Path:
    deploy = tmp_path / "deploy"
    deploy.mkdir()
    shutil.copy(PLANTILLA, deploy / "core-port.nft")
    shutil.copy(UNIDAD, deploy / "nucleo-firewall.service")
    texto = SCRIPT.read_text()
    nuevo = transform(texto)
    assert nuevo != texto
    copia = deploy / "instalar-firewall.sh"
    copia.write_text(nuevo)
    copia.chmod(0o755)
    return copia


def _inyectar_senal_al_inicio_de_al_salir(texto: str) -> str:
    marcador = "al_salir() {\n"
    inyeccion = marcador + (
        "  if [[ -z ${SENAL_INYECTADA:-} ]]; then SENAL_INYECTADA=1; kill -TERM $$; fi\n"
    )
    assert marcador in texto
    return texto.replace(marcador, inyeccion, 1)


def _inyectar_senal_tras_instalando_cero(texto: str) -> str:
    viejo = "    INSTALANDO=0\n    restaurar\n"
    nuevo = "    INSTALANDO=0\n    kill -TERM $$\n    restaurar\n"
    assert viejo in texto
    return texto.replace(viejo, nuevo, 1)


def test_una_senal_al_entrar_al_trap_exit_todavia_restaura(tmp_path: Path) -> None:
    copia = _copia_instalador(tmp_path, _inyectar_senal_al_inicio_de_al_salir)
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        unidad_previa=UNIDAD_VIEJA,
        falla_arranque=1,
        script=copia,
    )
    resultado = datos["resultado"]
    assert resultado.returncode == 143, (resultado.returncode, resultado.stderr)
    assert resultado.stderr.count("restauro lo anterior") == 1, resultado.stderr
    assert "no pude restaurar todo" not in resultado.stderr, resultado.stderr
    assert not datos["destino_nft"].exists()
    assert datos["destino_unidad"].read_text() == UNIDAD_VIEJA


def test_una_senal_entre_instalando_cero_y_restaurar_no_omite_la_restauracion(tmp_path: Path) -> None:
    copia = _copia_instalador(tmp_path, _inyectar_senal_tras_instalando_cero)
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        unidad_previa=UNIDAD_VIEJA,
        falla_arranque=1,
        script=copia,
    )
    resultado = datos["resultado"]
    assert resultado.returncode == 1, (resultado.returncode, resultado.stderr)
    assert resultado.stderr.count("restauro lo anterior") == 1, resultado.stderr
    assert "no pude restaurar todo" not in resultado.stderr, resultado.stderr
    assert not datos["destino_nft"].exists()


def test_limpiar_puede_correr_dos_veces(tmp_path: Path) -> None:
    puente = (
        f'. "{SCRIPT}"\n'
        'mkdir -p "$NUCLEO_RAIZ/tmp" "$NUCLEO_RAIZ/tmp/bak"\n'
        'TMP_NFT="$NUCLEO_RAIZ/tmp/a"; : > "$TMP_NFT"\n'
        'TMP_UNIDAD="$NUCLEO_RAIZ/tmp/b"; : > "$TMP_UNIDAD"\n'
        'TMP_DESTINO="$NUCLEO_RAIZ/tmp/c"; : > "$TMP_DESTINO"\n'
        'BACKUP_DIR="$NUCLEO_RAIZ/tmp/bak"; : > "$BACKUP_DIR/dentro"\n'
        "limpiar\n"
        "limpiar\n"
        "echo LIMPIO\n"
    )
    entorno = os.environ.copy()
    entorno["NUCLEO_RAIZ"] = str(tmp_path / "raiz")
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", "-c", puente],
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "LIMPIO" in resultado.stdout
    assert not list((tmp_path / "raiz" / "tmp").glob("*"))


@pytest.mark.parametrize("viva", [None, LISTA_MANUAL])
@pytest.mark.parametrize("falla", ["mktemp", "install", "chmod", "sync", "mv"])
def test_una_falla_antes_de_la_unidad_no_avisa_restauracion_falsa(
    tmp_path: Path, falla: str, viva: str | None
) -> None:
    opciones: dict[str, object] = {"viva": viva, "registro_respaldo": tmp_path / "respaldo.log"}
    if falla == "mktemp":
        opciones["falla_mktemp"] = 1
    elif falla == "install":
        opciones["falla_install_unidad"] = 1
    elif falla == "chmod":
        opciones["falla_chmod_temporal"] = 1
    elif falla == "sync":
        opciones["sync_observa"] = tmp_path / "observado.nft"
        opciones["sync_salida"] = 1
    elif falla == "mv":
        opciones["falla_mv"] = 1
    datos = _instalar(tmp_path, **opciones)
    resultado = datos["resultado"]
    assert resultado.returncode != 0, resultado.stderr
    assert "restauro lo anterior" in resultado.stderr
    assert "no pude restaurar todo" not in resultado.stderr, resultado.stderr
    assert not any(
        linea.startswith(("stop ", "disable ")) for linea in datos["systemctl"]
    ), datos["systemctl"]
    respaldo = Path((tmp_path / "respaldo.log").read_text().strip())
    assert not respaldo.exists()
    assert not list((tmp_path / "raiz" / "etc" / "nucleo").glob(".firewall.nft.*"))


@pytest.mark.parametrize("viva", [None, LISTA_MANUAL])
def test_una_falla_del_arranque_antes_de_cargar_la_tabla_no_avisa_de_mas(
    tmp_path: Path, viva: str | None
) -> None:
    datos = _instalar(
        tmp_path,
        viva=viva,
        falla_arranque=1,
        registro_respaldo=tmp_path / "respaldo.log",
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no pude restaurar todo" not in resultado.stderr, resultado.stderr
    respaldo = Path((tmp_path / "respaldo.log").read_text().strip())
    assert not respaldo.exists()
    if viva is not None:
        assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_no_reemplaza_la_tabla_viva_si_ya_coincide_con_la_previa(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        falla_arranque=1,
        rechaza_previa=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "nft rechazó la tabla previa" not in resultado.stderr, resultado.stderr
    assert "no pude restaurar todo" not in resultado.stderr, resultado.stderr
    assert "192.0.2.44" in (datos["nft_dir"] / "ultimo.nft").read_text()


def test_avisa_si_no_puede_cargar_la_tabla_previa(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_MANUAL,
        falla_despues_de_cargar=1,
        falla_carga_previa=1,
        registro_respaldo=tmp_path / "respaldo.log",
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert "no pude reponer la tabla previa" in resultado.stderr, resultado.stderr
    assert "la tabla viva anterior" in resultado.stderr, resultado.stderr
    respaldo = Path((tmp_path / "respaldo.log").read_text().strip())
    assert respaldo.is_dir()
    shutil.rmtree(respaldo)


def test_si_mv_falla_no_deja_el_temporal(tmp_path: Path) -> None:
    datos = _instalar(
        tmp_path,
        viva=LISTA_B4,
        archivo_previo=CONTENIDO_ARCHIVO_VIEJO,
        falla_mv=1,
    )
    resultado = datos["resultado"]
    assert resultado.returncode != 0
    assert datos["destino_nft"].read_text() == CONTENIDO_ARCHIVO_VIEJO
    assert not list((datos["destino_nft"].parent).glob(".firewall.nft.*"))


def test_una_senal_durante_sync_no_deja_el_temporal(tmp_path: Path) -> None:
    datos = _lanzar(tmp_path, viva=None, bloqueo_sync=True)
    proceso = datos["proceso"]
    _esperar_archivo(datos["marca"], proceso)
    destino = datos["raiz"] / "etc" / "nucleo"
    assert list(destino.glob(".firewall.nft.*")), "el temporal debía existir"
    os.killpg(os.getpgid(proceso.pid), signal.SIGTERM)
    salida, error = proceso.communicate(timeout=20)
    assert proceso.returncode == 143, (proceso.returncode, salida, error)
    assert not list(destino.glob(".firewall.nft.*")), list(destino.glob(".firewall.nft.*"))


def _fuente_restaurar(
    tmp_path: Path,
    lineas: list[str],
    *,
    estado: str = "ausente",
    env_extra: dict[str, str] | None = None,
):
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    nft_dir = tmp_path / "nft"
    nft_dir.mkdir()
    systemctl_dir = tmp_path / "systemctl"
    systemctl_dir.mkdir()
    _ejecutable(bin_dir / "systemctl", SYSTEMCTL_FALSO)
    _ejecutable(bin_dir / "nft", NFT_FALSO)
    (nft_dir / "estado").write_text(estado + "\n")
    if estado == "presente":
        (nft_dir / "ultimo.nft").write_text(LISTA_MANUAL)
    entorno = os.environ.copy()
    entorno.update(
        {
            "PATH": f"{bin_dir}:{entorno['PATH']}",
            "NUCLEO_RAIZ": str(tmp_path / "raiz"),
            "NFT_BIN": str(bin_dir / "nft"),
            "NFT_LOG": str(tmp_path / "nft.log"),
            "NFT_ESTADO": str(nft_dir / "estado"),
            "NFT_ESTADO_LOG": str(tmp_path / "nft-estado.log"),
            "NFT_DIR": str(nft_dir),
            "SYSTEMCTL_LOG": str(tmp_path / "systemctl.log"),
            "SYSTEMCTL_ESTADO_DIR": str(systemctl_dir),
        }
    )
    if env_extra:
        entorno.update(env_extra)
    puente = f'. "{SCRIPT}"\nset +e\n' + "\n".join(lineas) + "\n"
    return subprocess.run(
        [shutil.which("bash") or "bash", "-c", puente],
        capture_output=True,
        text=True,
        timeout=60,
        env=entorno,
    )


def test_restaurar_avisa_cuando_no_puede_reponer_archivo_unidad_y_bak(tmp_path: Path) -> None:
    resultado = _fuente_restaurar(
        tmp_path,
        [
            f'BACKUP_DIR="{tmp_path}/backup-vacio"',
            'mkdir -p "$BACKUP_DIR"',
            "HABIA_NFT=1; HABIA_UNIDAD=1; HABIA_BAK=1",
            "UNIDAD_INSTALADA=1; ESTABA_ACTIVA=1; ESTABA_HABILITADA=1",
            'TOCANDO_VIVO=0; RESTAURACION_FALLOS=""; CONSERVAR_RESPALDO=0',
            "restaurar",
            'printf "CONSERVA=%s\\n" "$CONSERVAR_RESPALDO"',
        ],
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "el archivo de reglas" in resultado.stderr, resultado.stderr
    assert "la unidad" in resultado.stderr, resultado.stderr
    assert "el respaldo .bak" in resultado.stderr, resultado.stderr
    assert "CONSERVA=1" in resultado.stdout


def test_restaurar_avisa_cuando_falla_systemctl(tmp_path: Path) -> None:
    unidad = tmp_path / "raiz" / "etc" / "systemd" / "system" / "nucleo-firewall.service"
    unidad.parent.mkdir(parents=True)
    unidad.write_text("unidad\n")
    resultado = _fuente_restaurar(
        tmp_path,
        [
            "HABIA_NFT=0; HABIA_UNIDAD=1; HABIA_BAK=0",
            "UNIDAD_INSTALADA=1; ESTABA_ACTIVA=0; ESTABA_HABILITADA=0",
            'TOCANDO_VIVO=0; RESTAURACION_FALLOS=""; CONSERVAR_RESPALDO=0',
            "restaurar",
            'printf "CONSERVA=%s\\n" "$CONSERVAR_RESPALDO"',
        ],
        env_extra={
            "SYSTEMCTL_UNIDAD": str(unidad),
            "SYSTEMCTL_FALLA_AL_DETENER": "1",
            "SYSTEMCTL_FALLA_AL_DESHABILITAR": "1",
        },
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "detener el servicio" in resultado.stderr, resultado.stderr
    assert "deshabilitar el servicio" in resultado.stderr, resultado.stderr
    assert "CONSERVA=1" in resultado.stdout


def test_restaurar_avisa_cuando_no_puede_borrar_la_tabla(tmp_path: Path) -> None:
    resultado = _fuente_restaurar(
        tmp_path,
        [
            "HABIA_NFT=0; HABIA_UNIDAD=0; HABIA_BAK=0",
            "UNIDAD_INSTALADA=0; ESTABA_ACTIVA=1; ESTABA_HABILITADA=1",
            'TOCANDO_VIVO=1; TABLA_PREVIA=""; RESTAURACION_FALLOS=""; CONSERVAR_RESPALDO=0',
            "restaurar",
            'printf "CONSERVA=%s\\n" "$CONSERVAR_RESPALDO"',
        ],
        estado="presente",
        env_extra={"NFT_FALLA_DELETE": "1"},
    )
    assert resultado.returncode == 0, resultado.stderr
    assert "borrar la tabla viva" in resultado.stderr, resultado.stderr
    assert "CONSERVA=1" in resultado.stdout


@pytest.mark.parametrize(
    "sentencia",
    [
        'include"otro.nft"',
        'include\\\n  "otro.nft"',
        "include\\",
        'define"x"=1',
        'redefine"x"=1',
        "undefine\\",
    ],
)
def test_rechaza_sentencias_pegadas_dentro_de_un_bloque(sentencia: str) -> None:
    texto = (
        "table inet nucleo {\n"
        "chain input {\n"
        f"  {sentencia}\n"
        '  iif "lo" accept\n'
        "}\n"
        "}\n"
    )
    resultado = _validar_plantilla(texto)
    assert resultado.returncode != 0
    assert "sentencia no permitida dentro de un bloque" in resultado.stderr


def test_una_palabra_que_solo_empieza_igual_no_es_la_sentencia() -> None:
    texto = (
        "table inet nucleo {\n"
        "chain input {\n"
        '  include_x "otro.nft"\n'
        '  define_y 1\n'
        '  iif "lo" accept\n'
        "}\n"
        "}\n"
    )
    resultado = _validar_plantilla(texto)
    assert resultado.returncode == 0, resultado.stderr


def test_falla_si_awk_no_puede_analizar_la_plantilla(tmp_path: Path) -> None:
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    real = shutil.which("awk")
    assert real
    _ejecutable(
        bin_dir / "awk",
        '#!/bin/sh\n[ "${FALLA_AWK:-0}" = "1" ] && exit 1\nexec "' + real + '" "$@"\n',
    )
    plantilla = tmp_path / "core-port.nft"
    plantilla.write_text(PLANTILLA.read_text())
    entorno = os.environ.copy()
    entorno["PATH"] = f"{bin_dir}:{entorno['PATH']}"
    entorno["NUCLEO_NFT"] = str(plantilla)
    entorno["FALLA_AWK"] = "1"
    resultado = subprocess.run(
        [shutil.which("bash") or "bash", str(SCRIPT), *valores()],
        capture_output=True,
        text=True,
        timeout=30,
        env=entorno,
    )
    assert resultado.returncode != 0, resultado.stdout
    assert "no pude analizar la plantilla" in resultado.stderr, resultado.stderr
    assert "simulación" not in resultado.stdout
