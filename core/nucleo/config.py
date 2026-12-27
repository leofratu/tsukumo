"""Configuración de Core. Los secretos se leen de archivos y no entran en los errores."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from decimal import Decimal
import os
from pathlib import Path
import re
import tomllib
from types import MappingProxyType
from typing import Any

from . import gemini_live, live
from .asistente import Asistente
from .budget import MAX_LIMIT_USD
from .dispositivos import Dispositivo, acciones, dominios, tipos, tipos_con_opcion
from .fsutil import revisar_migracion
from .idiomas import POR_DEFECTO, buscar
from .tablas import (
    ConfigError,
    _carpeta,
    _int,
    _secret,
    _service_url,
    _sin_sobrantes,
    _string,
    _table,
    _Tabla,
)
from .tipos import TIPOS
from .tipos.contrato import acciones_para
from .voz.registro import PROVEEDORES


@dataclass(frozen=True)
class Config:
    host: str
    port: int
    data_dir: Path
    heartbeat_ms: int
    voz: gemini_live.GeminiConfig | live.OpenAiConfig
    max_seconds: int
    ha_url: str
    ha_token: str = field(repr=False)
    control_flag_entity: str
    ha_timeout_s: float
    day_limit_usd: Decimal
    total_limit_usd: Decimal
    timezone: str
    live_provider: str = "gemini"
    lights: Mapping[str, str] = field(default_factory=lambda: MappingProxyType({}))
    dispositivos: Mapping[str, Dispositivo] = field(default_factory=lambda: MappingProxyType({}))
    confirm_seconds: float = 3.0
    encargos_enabled: bool = False
    encargos_por_dia: int = 10
    encargos_activos: int = 3
    encargos_texto_min: int = 3
    encargos_texto_max: int = 2000
    encargos_avisos: bool = True
    recordatorios_enabled: bool = True
    recordatorios_max_activos: int = 50
    recordatorios_texto_max: int = 200
    idioma: str = POR_DEFECTO
    memoria_local: bool = False
    asistente: Asistente = Asistente()

    @property
    def con_memoria(self) -> bool:
        """Hay dónde guardar notas: en `data_dir` o en Home Assistant."""
        return self.memoria_local or self.con_casa

    @property
    def con_casa(self) -> bool:
        """Hay [home_assistant]: sin él no hay herramientas de casa."""
        return bool(self.ha_url)

    def clave_de(self, provider: str) -> str:
        """La clave de ese proveedor; vacía si no es el activo."""
        return self.voz.key if provider == self.live_provider else ""

    @property
    def budget_path(self) -> Path:
        return self.data_dir / "budget.json"


def load_config(path: Path) -> Config:
    try:
        raw = tomllib.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, tomllib.TOMLDecodeError) as exc:
        raise ConfigError("no se pudo leer la configuración") from exc
    if not isinstance(raw, dict):
        raise ConfigError("la configuración no es una tabla")
    raw = _Tabla(raw)
    server = _Tabla(_table(raw, "server"))
    con_casa = "home_assistant" in raw
    home = _Tabla(_table(raw, "home_assistant") if con_casa else {})
    budget = _Tabla(_table(raw, "budget"))
    lights = _lights(_table(raw, "luces") if "luces" in raw else {})
    dispositivos = _dispositivos(raw.get("dispositivos"))
    if not con_casa:
        for seccion, contenido in (("luces", lights), ("dispositivos", dispositivos)):
            if contenido:
                raise ConfigError(f"falta la tabla home_assistant: la necesita [{seccion}]")
    confirm_seconds = _confirm_seconds(home)
    encargos = _encargos(raw)
    recordatorios = _recordatorios(raw)
    memoria_local = _memoria_local(raw, con_casa)
    provider = _provider(raw)
    idioma = _idioma(raw)
    admitidos = PROVEEDORES[provider].idiomas
    if admitidos is not None and idioma not in admitidos:
        raise ConfigError(
            f"live.provider {provider} solo admite live.idioma {', '.join(sorted(admitidos))}"
        )
    voz, max_seconds = PROVEEDORES[provider].leer_config(raw, idioma)
    # Aunque el proveedor activo no la lea, una tabla tiene que ser una tabla.
    for name in (t for nombre, p in PROVEEDORES.items() for t in (nombre, *p.tablas_extra)):
        if name in raw and not isinstance(raw[name], dict):
            raise ConfigError(f"{name} tiene que ser una tabla")
    control_entity = _string(home, "control_flag_entity", "home_assistant") if con_casa else ""
    if control_entity in lights.values() or any(
        device.entidad == control_entity for device in dispositivos.values()
    ):
        raise ConfigError("control_flag_entity no puede ser una entidad de luces o dispositivos")
    # La tabla del proveedor que no está activo no se lee, pero es válida.
    _sin_sobrantes(raw, "configuración", raw.leidas | PROVEEDORES.keys())
    config = Config(
        host=_host(server),
        port=_port(server),
        data_dir=_data_dir(server),
        heartbeat_ms=_int(server, "heartbeat_ms", "server", minimum=200),
        voz=voz,
        max_seconds=max_seconds,
        ha_url=_service_url(home, "url", "home_assistant") if con_casa else "",
        ha_token=_secret(_string(home, "token_file", "home_assistant"), "home_assistant.token_file")
        if con_casa
        else "",
        control_flag_entity=control_entity,
        ha_timeout_s=float(_int(home, "timeout_seconds", "home_assistant", minimum=1)) if con_casa else 0.0,
        day_limit_usd=_money(budget, "day_limit_usd", "budget"),
        total_limit_usd=_money(budget, "total_limit_usd", "budget"),
        timezone=_string(budget, "timezone", "budget"),
        live_provider=provider,
        idioma=idioma,
        asistente=_asistente(raw),
        lights=lights,
        dispositivos=dispositivos,
        confirm_seconds=confirm_seconds,
        **encargos,
        **recordatorios,
        memoria_local=memoria_local,
    )
    # Al final: recién aquí se consultaron todas las claves válidas.
    _sin_sobrantes(server, "server")
    _sin_sobrantes(home, "home_assistant")
    _sin_sobrantes(budget, "budget")
    return config


_DEFECTO_DATOS = "~/.local/share/nucleo"


def _data_dir(server: dict[str, Any]) -> Path:
    if "data_dir" in server:
        data_dir = _carpeta(_string(server, "data_dir", "server"), "server.data_dir")
    else:
        data_dir = Path(os.path.expanduser(_DEFECTO_DATOS))
    try:
        revisar_migracion(data_dir)
    except ValueError as exc:
        raise ConfigError(str(exc)) from None
    return data_dir


_ROOM = re.compile(r"^[a-z][a-z0-9_]{0,31}$")
_OBJECT_ID = re.compile(r"^(?!_)[a-z0-9_]+(?<!_)$")
_LIGHT_DOMAINS = frozenset({"light", "switch"})


def _lights(table: dict[str, Any]) -> Mapping[str, str]:
    lights: dict[str, str] = {}
    seen: set[str] = set()
    for key, value in table.items():
        if not isinstance(key, str) or _ROOM.fullmatch(key) is None:
            raise ConfigError("luces tiene una clave que no es un nombre simple")
        if not isinstance(value, str) or not _light_entity(value):
            raise ConfigError("luces tiene un id mal formado")
        if value in seen:
            raise ConfigError("luces repite un id")
        seen.add(value)
        lights[key] = value
    return MappingProxyType(lights)


def _light_entity(value: str) -> bool:
    domain, dot, obj = value.partition(".")
    if dot != "." or "." in obj or domain not in _LIGHT_DOMAINS:
        return False
    if "__" in obj or _OBJECT_ID.fullmatch(obj) is None:
        return False
    return True


def _dispositivos(table: Any) -> Mapping[str, Dispositivo]:
    if table is None:
        return MappingProxyType({})
    if not isinstance(table, dict):
        raise ConfigError("dispositivos tiene que ser una tabla")
    devices: dict[str, Dispositivo] = {}
    seen: set[str] = set()
    for key, value in table.items():
        if not isinstance(key, str) or _ROOM.fullmatch(key) is None:
            raise ConfigError("dispositivos tiene una clave que no es un nombre simple")
        if not isinstance(value, dict):
            raise ConfigError(f"dispositivos.{key} no es una tabla")
        value = _Tabla(value)
        tipo = value.get("tipo")
        entidad = value.get("entidad")
        descripcion = value.get("descripcion", "")
        confirmar = value.get("confirmar", [])
        con_opcion = tipos_con_opcion()
        escritas = {nombre: value.get(nombre) for nombre in con_opcion if nombre in value}
        propias = TIPOS[tipo].opciones if isinstance(tipo, str) and tipo in tipos() else None
        validas = {
            clave for clave in value.leidas
            if propias is None or clave not in con_opcion or clave in propias
        }
        # Sola, una clave de otro tipo tiene su propio mensaje más abajo.
        if set(value) - value.leidas:
            ajenas = {
                clave: ", ".join(con_opcion[clave]) for clave in value if clave in value.leidas - validas
            }
            _sin_sobrantes(value, f"dispositivos.{key}", validas, ajenas)
        if not isinstance(tipo, str) or tipo not in tipos():
            dado = f'tipo desconocido "{tipo}"' if "tipo" in value else "falta tipo"
            raise ConfigError(f"dispositivos.{key}: {dado}; los tipos son {', '.join(sorted(tipos()))}")
        if not isinstance(entidad, str) or not _device_entity(entidad, tipo):
            raise ConfigError(f"dispositivos.{key} tiene un id que no corresponde al tipo")
        if entidad in seen:
            raise ConfigError(f"dispositivos.{key} repite un id")
        seen.add(entidad)
        if not isinstance(descripcion, str):
            raise ConfigError(f"dispositivos.{key}.descripcion tiene que ser texto")
        if not isinstance(confirmar, list) or any(not isinstance(item, str) for item in confirmar):
            raise ConfigError(f"dispositivos.{key}.confirmar tiene que ser una lista de acciones")
        permitidas = acciones_para(TIPOS[tipo], escritas)
        for numero, item in enumerate(confirmar, start=1):
            if item not in permitidas:
                # Solo se repite una acción que existe: lo demás puede ser un secreto mal puesto.
                conocida = any(item in acciones(otro) for otro in tipos())
                cual = item if conocida else f"la número {numero}"
                raise ConfigError(
                    f"dispositivos.{key}.confirmar tiene una acción que no corresponde al tipo: {cual}"
                )
        for nombre, escrito in escritas.items():
            donde = f"dispositivos.{key}.{nombre}"
            opcion = TIPOS[tipo].opciones.get(nombre)
            if opcion is None:
                raise ConfigError(f"{donde} solo vale para {', '.join(con_opcion[nombre])}")
            try:
                opcion.validar(escrito)
            except ValueError as error:
                raise ConfigError(f"{donde} {error}") from None
            for otra in opcion.no_junto_con:
                if otra in value:
                    raise ConfigError(f"{donde} no va junto con {otra}")
        devices[key] = Dispositivo(
            nombre=key,
            tipo=tipo,
            entidad=entidad,
            descripcion=descripcion.strip(),
            confirmar=frozenset(confirmar),
            opciones=MappingProxyType(escritas),
        )
    return MappingProxyType(devices)


def _device_entity(value: str, tipo: str) -> bool:
    domain, dot, obj = value.partition(".")
    if dot != "." or "." in obj or domain not in dominios(tipo):
        return False
    if "__" in obj or _OBJECT_ID.fullmatch(obj) is None:
        return False
    return True


def _encargos(raw: dict[str, Any]) -> dict[str, Any]:
    table = raw.get("encargos")
    if table is None:
        return {}
    if not isinstance(table, dict):
        raise ConfigError("encargos tiene que ser una tabla")
    table = _Tabla(table)
    enabled = table.get("enabled", False)
    if not isinstance(enabled, bool):
        raise ConfigError("encargos.enabled tiene que ser true o false")
    avisos = table.get("avisos", True)
    if not isinstance(avisos, bool):
        raise ConfigError("encargos.avisos tiene que ser true o false")
    por_dia = _entero_positivo(table, "por_dia", "encargos", 10)
    activos = _entero_positivo(table, "activos", "encargos", 3)
    texto_min = _entero_positivo(table, "texto_min", "encargos", 3)
    texto_max = _entero_positivo(table, "texto_max", "encargos", 2000)
    _sin_sobrantes(table, "encargos")
    if texto_min > texto_max:
        raise ConfigError("encargos.texto_min no puede pasar de texto_max")
    return {
        "encargos_enabled": enabled,
        "encargos_por_dia": por_dia,
        "encargos_activos": activos,
        "encargos_texto_min": texto_min,
        "encargos_texto_max": texto_max,
        "encargos_avisos": avisos,
    }


def _recordatorios(raw: dict[str, Any]) -> dict[str, Any]:
    table = raw.get("recordatorios")
    if table is None:
        return {}
    if not isinstance(table, dict):
        raise ConfigError("recordatorios tiene que ser una tabla")
    table = _Tabla(table)
    enabled = table.get("enabled", True)
    if not isinstance(enabled, bool):
        raise ConfigError("recordatorios.enabled tiene que ser true o false")
    max_activos = _entero_positivo(table, "max_activos", "recordatorios", 50)
    texto_max = _entero_positivo(table, "texto_max", "recordatorios", 200)
    _sin_sobrantes(table, "recordatorios")
    return {
        "recordatorios_enabled": enabled,
        "recordatorios_max_activos": max_activos,
        "recordatorios_texto_max": texto_max,
    }


def _memoria_local(raw: dict[str, Any], con_casa: bool) -> bool:
    """Sin [home_assistant] la memoria es local; con él, solo si el TOML lo pide."""
    table = raw.get("memoria", {})
    if not isinstance(table, dict):
        raise ConfigError("memoria tiene que ser una tabla")
    table = _Tabla(table)
    donde = table.get("donde", "home_assistant" if con_casa else "local")
    if donde not in ("local", "home_assistant"):
        raise ConfigError('memoria.donde tiene que ser "local" o "home_assistant"')
    if donde == "home_assistant" and not con_casa:
        raise ConfigError("falta la tabla home_assistant: la necesita [memoria]")
    _sin_sobrantes(table, "memoria")
    return donde == "local"


def _entero_positivo(table: dict[str, Any], key: str, section: str, default: int) -> int:
    if key not in table:
        return default
    value = table[key]
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise ConfigError(f"{section}.{key} tiene que ser un entero >= 1")
    return value


def _confirm_seconds(table: dict[str, Any]) -> float:
    if "confirm_seconds" not in table:
        return 3.0
    value = table["confirm_seconds"]
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not (0 < float(value) <= 30):
        raise ConfigError("home_assistant.confirm_seconds tiene que ser mayor que 0 y hasta 30")
    return float(value)


def _provider(raw: dict[str, Any]) -> str:
    table = raw.get("live")
    if table is None:
        return "gemini"
    if not isinstance(table, dict):
        raise ConfigError("live tiene que ser una tabla")
    table = _Tabla(table)
    value = table.get("provider", "gemini")
    # Las validan _idioma y _asistente; aquí cuentan como claves conocidas.
    for key in ("idioma", "nombre", "activacion", "habla", "escucha"):
        table.get(key)
    _sin_sobrantes(table, "live")
    if not isinstance(value, str) or value not in PROVEEDORES:
        *primeros, ultimo = PROVEEDORES
        if primeros:
            union = "u" if ultimo.startswith(("o", "ho")) else "o"
            ultimo = f"{', '.join(primeros)} {union} {ultimo}"
        raise ConfigError(f"live.provider tiene que ser {ultimo}")
    return value


def _idioma(raw: dict[str, Any]) -> str:
    value = raw.get("live", {}).get("idioma", POR_DEFECTO)
    if not isinstance(value, str):
        raise ConfigError("live.idioma tiene que ser texto")
    try:
        buscar(value)
    except ValueError as exc:
        raise ConfigError(str(exc)) from None
    return value


def _asistente(raw: dict[str, Any]) -> Asistente:
    table = raw.get("live", {})
    valores: dict[str, str] = {}
    for key in ("nombre", "habla", "escucha", "activacion"):
        if key not in table:
            continue
        value = table[key]
        if not isinstance(value, str) or not value.strip():
            raise ConfigError(f"live.{key} tiene que ser un texto que no esté vacío")
        if any(ord(char) < 0x20 or char in "\x7f\x85\u2028\u2029" for char in value):
            raise ConfigError(f"live.{key} no puede tener saltos de línea ni caracteres de control")
        if len(value.strip()) > 80:
            raise ConfigError(f"live.{key} no puede pasar de 80 caracteres")
        limpio = value.strip()
        if key == "activacion" and re.match(r"(?:oye|hey)\b", limpio, re.IGNORECASE):
            raise ConfigError(
                f"live.{key} tiene que ser solo la palabra de activación, sin «Oye» ni «Hey»"
            )
        valores[key] = limpio
    return Asistente(**valores)


def _host(table: dict[str, Any]) -> str:
    return _string(table, "host", "server")


def _port(table: dict[str, Any]) -> int:
    return check_port(table.get("port"))


def check_port(value: object) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0 or value > 65535:
        raise ConfigError("server.port tiene que ser un puerto")
    return value


def _money(table: dict[str, Any], key: str, section: str) -> Decimal:
    raw = _string(table, key, section)
    try:
        amount = Decimal(raw)
    except Exception as exc:
        raise ConfigError(f"{section}.{key} no es un monto") from exc
    if not amount.is_finite() or amount > MAX_LIMIT_USD:
        raise ConfigError(
            f"{section}.{key} tiene que ser un número de hasta {MAX_LIMIT_USD} (no vale inf ni nan); "
            'para un tope alto escribe una cifra grande, por ejemplo "1000000"'
        )
    if amount <= 0:
        raise ConfigError(f"{section}.{key} tiene que ser positivo")
    return amount


