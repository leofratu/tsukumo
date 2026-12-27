"""Casos de CoreServer que faltaban: candados, rutas y ayudantes de herramientas."""

from __future__ import annotations

import asyncio
import hashlib
import json
import time
from pathlib import Path

import pytest

from nucleo import herramientas as herramientas_module, rutas_recordatorios, server as server_module
from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.encargos import (
    Corrupto,
    EstadoInvalido,
    IntentoInvalido,
    NoExiste as EncargoNoExiste,
    ResumenInvalido,
    TransicionInvalida,
)
from nucleo.recordatorios import (
    FechaInvalida,
    HoraInvalida,
    LimiteActivos,
    NecesitaPrecision,
    NoExiste as RecordatorioNoExiste,
    OcurrenciaNoExiste,
    Pasado,
    RecordatoriosError,
    TextoInvalido,
    TipoInvalido,
    YaCancelado,
)
from nucleo.redact import leaks as _leaks
from nucleo.respuestas import _ejecutar_con_candado
from nucleo.voz import gemini as gemini_module
from nucleo.voz import openai as openai_module
from nucleo.server import (
    CoreServer,
    _Slot,
    _queue_get,
    _valid_offer,
    assert_host,
)
from test_core import OFFER_AUDIO, write_config


class _Transporte:
    def __init__(self, closing: bool) -> None:
        self._closing = closing

    def is_closing(self) -> bool:
        return self._closing


class _Peticion:
    """Petición mínima: lo que leen los handlers sin pasar por HTTP."""

    def __init__(
        self,
        *,
        body: object = None,
        token: str | None = None,
        match: dict | None = None,
        gone: bool = False,
        json_error: Exception | None = None,
    ) -> None:
        self.headers = {"Authorization": f"Bearer {token}"} if token else {}
        self.match_info = match or {}
        self.transport = None if gone else _Transporte(False)
        self._body = body
        self._json_error = json_error

    async def json(self) -> object:
        if self._json_error is not None:
            raise self._json_error
        return self._body

    async def text(self) -> str:
        if self._json_error is not None:
            raise self._json_error
        if self._body is None:
            return ""
        return json.dumps(self._body)


def _digest(token: str) -> str:
    return hashlib.sha256(bytes.fromhex(token)).hexdigest()


def _servidor(tmp_path: Path, extra: str = "") -> tuple[CoreServer, str]:
    path = write_config(tmp_path)
    if extra:
        path.write_text(path.read_text(encoding="utf-8") + "\n" + extra, encoding="utf-8")
    server = CoreServer(load_config(path))
    token = enroll(server.config.data_dir, "tablet")
    return server, token


def _servidor_gemini(tmp_path: Path, extra: str = "") -> tuple[CoreServer, str]:
    from test_gemini import _gemini_toml

    path = _gemini_toml(
        tmp_path / "gemini",
        provider="gemini",
        include_openai=False,
        openai_key_exists=False,
    )
    if extra:
        path.write_text(path.read_text(encoding="utf-8") + "\n" + extra, encoding="utf-8")
    server = CoreServer(load_config(path))
    token = enroll(server.config.data_dir, "tablet")
    return server, token


def _agregar_slot(
    server: CoreServer,
    token: str,
    session_id: str = "sess-1",
    *,
    expires_at: float | None = None,
    started: float | None = None,
) -> _Slot:
    ahora = time.monotonic()
    slot = _Slot(
        device="tablet",
        token_sha256=_digest(token),
        started=ahora if started is None else started,
        expires_at=ahora + 60 if expires_at is None else expires_at,
        session_id=session_id,
    )
    server._slots.append(slot)
    return slot


def _cuerpo(respuesta) -> dict:
    return json.loads(respuesta.text)


async def test_el_candado_no_empieza_cuando_el_plazo_ya_paso() -> None:
    llamada: list[int] = []

    def trabajo() -> int:
        llamada.append(1)
        return 1

    loop = asyncio.get_running_loop()
    estado, resultado = await _ejecutar_con_candado(
        asyncio.Lock(), loop.time() - 1.0, trabajo
    )
    assert (estado, resultado) == ("no_empezo", None)
    assert llamada == []


def test_la_sesion_rechaza_json_ilegible_y_cuerpos_que_no_son_objeto(tmp_path: Path) -> None:
    server, token = _servidor(tmp_path)

    async def escenario() -> None:
        roto = _Peticion(
            token=token,
            json_error=json.JSONDecodeError("roto", "no-json", 0),
        )
        respuesta = await server._session(roto)
        assert respuesta.status == 400
        assert _cuerpo(respuesta) == {"error": "bad_request"}

        lista = _Peticion(token=token, body=["no", "es", "objeto"])
        respuesta = await server._session(lista)
        assert respuesta.status == 400
        assert _cuerpo(respuesta) == {"error": "bad_request"}

    asyncio.run(escenario())


def test_la_sesion_retira_el_slot_si_el_cliente_se_fue_al_abrir(tmp_path: Path) -> None:
    server, token = _servidor(tmp_path)

    async def abrir_y_desaparecer(slot, device, offer, request):
        slot.session_id = "live-gone"
        from nucleo.server import _json

        return _json({"ok": True})

    async def escenario() -> None:
        server._open_session = abrir_y_desaparecer
        peticion = _Peticion(
            token=token,
            body={"mode": "station", "offer_sdp": OFFER_AUDIO},
            gone=True,
        )
        respuesta = await server._session(peticion)
        assert respuesta.status == 200
        assert server._slots == []

    asyncio.run(escenario())


def test_la_ruta_de_herramientas_rechaza_json_ilegible(tmp_path: Path) -> None:
    server, token = _servidor_gemini(tmp_path)

    async def escenario() -> None:
        peticion = _Peticion(
            token=token,
            match={"session_id": "sess-1"},
            json_error=json.JSONDecodeError("roto", "no-json", 0),
        )
        respuesta = await server._tool(peticion)
        assert respuesta.status == 400
        assert _cuerpo(respuesta) == {"error": "bad_request"}

    asyncio.run(escenario())


def test_la_herramienta_de_recordatorios_pasa_por_el_candado(tmp_path: Path) -> None:
    server, token = _servidor_gemini(tmp_path)

    async def escenario() -> None:
        slot = _agregar_slot(server, token)
        peticion = _Peticion(
            token=token,
            match={"session_id": slot.session_id},
            body={
                "call_id": "c1",
                "name": "crear_recordatorio",
                "arguments": {"tipo": "temporizador", "texto": "agua", "en_minutos": 5},
            },
        )
        respuesta = await server._tool(peticion)
        payload = _cuerpo(respuesta)
        assert respuesta.status == 200
        assert payload["is_error"] is False
        assert payload["result"].startswith("Quedó para ")

    asyncio.run(escenario())


def test_la_herramienta_avisa_no_empezo_sin_presupuesto_de_encargos(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path, "[encargos]\nenabled = true\n")
    monkeypatch.setattr(herramientas_module, "_ENCARGOS_BUDGET_S", -1.0)

    async def escenario() -> None:
        slot = _agregar_slot(server, token)
        peticion = _Peticion(
            token=token,
            match={"session_id": slot.session_id},
            body={
                "call_id": "c1",
                "name": "encargar",
                "arguments": {"texto": "revisa el correo"},
            },
        )
        respuesta = await server._tool(peticion)
        payload = _cuerpo(respuesta)
        assert payload["is_error"] is True
        assert payload["result"] == "No alcancé a anotarlo; pídemelo de nuevo."

    asyncio.run(escenario())


def test_la_herramienta_avisa_no_empezo_sin_presupuesto_de_recordatorios(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    monkeypatch.setattr(herramientas_module, "_RECORDATORIOS_BUDGET_S", -1.0)

    async def escenario() -> None:
        slot = _agregar_slot(server, token)
        peticion = _Peticion(
            token=token,
            match={"session_id": slot.session_id},
            body={"call_id": "c1", "name": "consultar_recordatorios", "arguments": {}},
        )
        respuesta = await server._tool(peticion)
        payload = _cuerpo(respuesta)
        assert payload["is_error"] is True
        assert payload["result"] == "No alcancé a leer los recordatorios; pídemelo de nuevo."

    asyncio.run(escenario())


def test_la_herramienta_espera_el_candado_de_recordatorios(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    monkeypatch.setattr(herramientas_module, "_RECORDATORIOS_BUDGET_S", 0.01)

    async def escenario() -> None:
        slot = _agregar_slot(server, token)
        candado = asyncio.Lock()
        slot.tool_locks["recordatorios"] = candado
        await candado.acquire()
        try:
            peticion = _Peticion(
                token=token,
                match={"session_id": slot.session_id},
                body={"call_id": "c1", "name": "consultar_recordatorios", "arguments": {}},
            )
            respuesta = await server._tool(peticion)
        finally:
            candado.release()
        payload = _cuerpo(respuesta)
        assert payload["is_error"] is True
        assert "No alcancé a leer" in payload["result"]

    asyncio.run(escenario())


def test_herramienta_de_recordatorios_sin_store(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[recordatorios]\nenabled = false\n")
    salida = server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
    assert salida == {"result": "No tengo esa herramienta.", "is_error": True}

    async def escenario() -> None:
        slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
        salida = await server._herramientas._run_recordatorio_tool_async(
            "consultar_recordatorios", {}
        )
        assert salida == {"result": "No tengo esa herramienta.", "is_error": True}

    asyncio.run(escenario())


def test_crear_recordatorio_invalido_traduce_cada_error(tmp_path: Path) -> None:
    server, _token = _servidor(
        tmp_path, "[recordatorios]\nmax_activos = 1\n"
    )
    store = server._recordatorios
    assert store is not None

    tipo = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "aviso", "texto": "hola"}
    )
    assert tipo["is_error"] is True
    assert "recordatorio, alarma o temporizador" in tipo["result"]

    hora = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "alarma", "texto": "hola", "hora": "99:99"}
    )
    assert hora["is_error"] is True
    assert "hora" in hora["result"].lower()

    texto = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "recordatorio", "texto": "", "hora": "19:00"}
    )
    assert texto["is_error"] is True
    assert "caracteres" in texto["result"]

    primero = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "recordatorio", "texto": "uno", "hora": "19:00"}
    )
    assert primero["is_error"] is False
    lleno = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "recordatorio", "texto": "dos", "hora": "20:00"}
    )
    assert lleno["is_error"] is True
    assert "un recordatorio activo" in lleno["result"]


def test_crear_recordatorio_repetido_y_consultar_vacio(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    vacio = server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
    assert vacio == {"result": "No hay recordatorios activos.", "is_error": False}

    args = {"tipo": "recordatorio", "texto": "uno", "hora": "19:00"}
    server._herramientas._run_recordatorio_tool("crear_recordatorio", args)
    repetido = server._herramientas._run_recordatorio_tool("crear_recordatorio", args)
    assert repetido["is_error"] is False
    assert repetido["result"].startswith("Ya estaba puesto para ")


def test_cancelar_recordatorio_por_id_y_por_ambiguedad(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    item, _ = store.crear("recordatorio", texto="uno", hora="19:00")

    por_id = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"id": item["id"]}
    )
    assert por_id["is_error"] is False
    assert por_id["result"] == f"Cancelé el recordatorio «uno» para {item['proxima_texto']}."

    candidatos = [
        {
            "id": "aaaa0001",
            "texto": "uno",
            "proxima_texto": "hoy 19:00",
        }
    ]
    store.cancelar = lambda **kwargs: (_ for _ in ()).throw(
        NecesitaPrecision(candidatos)
    )
    varios = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"hora": "19:00", "ambigua": True}
    )
    assert varios["is_error"] is False
    assert "¿Cuál cancelo?" in varios["result"]
    assert "aaaa0001" in varios["result"]

    store.cancelar = lambda **kwargs: (_ for _ in ()).throw(
        RecordatorioNoExiste("no hay")
    )
    ausente = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "nada"}
    )
    assert ausente == {"result": "No hay.", "is_error": True}


def test_cancelar_recordatorio_traduce_errores_y_fallos_del_disco(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(TipoInvalido())
    )
    tipo = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"texto": "x"})
    assert tipo["is_error"] is True
    assert "recordatorio, alarma o temporizador" in tipo["result"]

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(HoraInvalida("mala"))
    )
    hora = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"hora": "x"})
    assert hora == {"result": "mala.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(FechaInvalida("fecha"))
    )
    fecha = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"fecha": "x"})
    assert fecha == {"result": "fecha.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(Pasado("pasado"))
    )
    pasado = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"texto": "x"})
    assert pasado == {"result": "pasado.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(TextoInvalido())
    )
    texto = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"texto": "x"})
    assert texto["is_error"] is True
    assert "hasta 200 caracteres" in texto["result"]

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(LimiteActivos())
    )
    limite = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"texto": "x"})
    assert limite["is_error"] is True
    assert "50 recordatorios activos" in limite["result"]

    monkeypatch.setattr(
        store, "crear", lambda *a, **kw: (_ for _ in ()).throw(RecordatoriosError())
    )
    guardar = server._herramientas._run_recordatorio_tool(
        "crear_recordatorio", {"tipo": "recordatorio", "texto": "x", "hora": "19:00"}
    )
    assert guardar == {"result": "No pude guardarlo. No quedó puesto.", "is_error": True}

    monkeypatch.setattr(
        store, "consultar", lambda: (_ for _ in ()).throw(OSError("disco"))
    )
    leer = server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
    assert leer == {"result": "No pude leer los recordatorios.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda **kw: (_ for _ in ()).throw(OSError("disco"))
    )
    borrar = server._herramientas._run_recordatorio_tool("cancelar_recordatorio", {"texto": "x"})
    assert borrar == {
        "result": "No pude guardar la cancelación. No lo doy por cancelado.",
        "is_error": True,
    }


def test_herramienta_async_de_recordatorios_no_termina_a_tiempo(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path)

    def lento(name: str, arguments: dict) -> dict:
        time.sleep(0.15)
        return {"result": "tarde", "is_error": False}

    monkeypatch.setattr(server._herramientas, "_run_recordatorio_tool", lento)

    async def escenario() -> None:
        slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
        limite = asyncio.get_running_loop().time() + 0.02
        salida = await server._herramientas._run_recordatorio_tool_async(
            "consultar_recordatorios", {}, limite
        )
        assert salida == {
            "result": "No sé si alcancé a leer los recordatorios; no puedo confirmarlo todavía.",
            "is_error": True,
        }
        await asyncio.sleep(0.2)

    asyncio.run(escenario())


class _HAConAvisos:
    def __init__(self, resultado: bool = True, error: Exception | None = None) -> None:
        self.resultado = resultado
        self.error = error
        self.mensajes: list[str] = []

    async def aviso_recordatorio(self, mensaje: str, **_kwargs) -> bool:
        self.mensajes.append(mensaje)
        if self.error is not None:
            raise self.error
        return self.resultado


def test_el_aviso_perdido_confirma_falla_y_tolera_errores(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    llamadas: list[tuple[str, dict]] = []

    def confirmar(**kwargs) -> None:
        llamadas.append(("confirmar", kwargs))

    def fallar(**kwargs) -> None:
        llamadas.append(("fallar", kwargs))

    store.vigente = lambda aviso: True
    store.confirmar = confirmar
    store.fallar = fallar
    ha = _HAConAvisos(resultado=True)
    server._home_assistant = lambda: ha
    aviso = {"perdido": True, "perdido_id": "p1", "cuantos": 3, "texto": "despertar"}

    async def escenario() -> None:
        await server._avisos.enviar(aviso)
        assert llamadas == [("confirmar", {"perdido_id": "p1"})]
        assert "3 avisos" in ha.mensajes[0]

        llamadas.clear()
        ha.resultado = False
        await server._avisos.enviar(aviso)
        assert llamadas == [("fallar", {"perdido_id": "p1"})]

        llamadas.clear()
        ha.error = RuntimeError("sin ha")
        await server._avisos.enviar(aviso)
        assert llamadas == [("fallar", {"perdido_id": "p1"})]

        llamadas.clear()
        ha.error = None
        ha.resultado = True

        def no_existe(**kwargs) -> None:
            raise OcurrenciaNoExiste()

        store.confirmar = no_existe
        await server._avisos.enviar(aviso)
        assert llamadas == []

        def disco_lleno(**kwargs) -> None:
            raise OSError("lleno")

        store.fallar = disco_lleno
        ha.resultado = False
        await server._avisos.enviar(aviso)
        assert llamadas == []

    asyncio.run(escenario())


def test_el_aviso_normal_confirma_falla_y_omite_errores(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    llamadas: list[tuple[str, dict]] = []
    store.vigente = lambda aviso: True
    store.confirmar = lambda *a, **kw: llamadas.append(("confirmar", kw))
    store.fallar = lambda *a, **kw: llamadas.append(("fallar", kw))
    ha = _HAConAvisos(resultado=True)
    server._home_assistant = lambda: ha
    aviso = {"ocurrencia": "o1", "envio": 7, "vencimiento": time.time()}

    async def escenario() -> None:
        await server._avisos.enviar(aviso)
        assert llamadas == [("confirmar", {"envio": 7})]

        llamadas.clear()
        ha.error = RuntimeError("sin ha")
        await server._avisos.enviar(aviso)
        assert llamadas == [("fallar", {"envio": 7})]

        llamadas.clear()
        ha.error = None
        store.confirmar = lambda *a, **kw: (_ for _ in ()).throw(OcurrenciaNoExiste())
        await server._avisos.enviar(aviso)
        assert llamadas == []

        store.fallar = lambda *a, **kw: (_ for _ in ()).throw(OSError("disco"))
        ha.resultado = False
        await server._avisos.enviar(aviso)
        assert llamadas == []

    asyncio.run(escenario())


def test_el_aviso_se_descarta_si_ya_no_esta_vigente(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    store.vigente = lambda aviso: (_ for _ in ()).throw(OSError("disco"))
    ha = _HAConAvisos()
    server._home_assistant = lambda: ha

    async def escenario() -> None:
        await server._avisos.enviar({"ocurrencia": "o1", "vencimiento": time.time()})
        assert ha.mensajes == []

    asyncio.run(escenario())


def test_el_bucle_de_recordatorios_sin_store_termina_de_inmediato(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[recordatorios]\nenabled = false\n")

    async def escenario() -> None:
        await asyncio.wait_for(server._avisos.correr(), timeout=1.0)
        assert server._recordatorios is None

    asyncio.run(escenario())


def test_el_bucle_corta_si_el_servidor_se_detiene(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    enviados: list[dict] = []

    def avisos(now=None) -> list[dict]:
        server._avisos._detenido = True
        return [{"ocurrencia": "o1"}]

    store.avisos = avisos
    store.segundos_hasta_proximo = lambda: 0.0
    server._avisos.enviar = enviados.append  # type: ignore[method-assign]

    async def escenario() -> None:
        await server._avisos.correr()
        assert enviados == []

    asyncio.run(escenario())


def test_el_bucle_propaga_la_cancelacion(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    store.avisos = lambda: (_ for _ in ()).throw(asyncio.CancelledError())

    async def escenario() -> None:
        with pytest.raises(asyncio.CancelledError):
            await server._avisos.correr()

    asyncio.run(escenario())


def test_las_rutas_de_recordatorios_avisan_sin_store(tmp_path: Path) -> None:
    server, token = _servidor(tmp_path, "[recordatorios]\nenabled = false\n")

    async def escenario() -> None:
        lista = await rutas_recordatorios.lista(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios, _Peticion(token=token))
        assert lista.status == 404
        visto = await rutas_recordatorios.visto(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match={"ocurrencia": "o1"})
        )
        assert visto.status == 404
        posponer = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match={"ocurrencia": "o1"}, body={"minutos": 5})
        )
        assert posponer.status == 404

    asyncio.run(escenario())


def test_las_rutas_de_recordatorios_traducen_errores_del_store(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None

    monkeypatch.setattr(
        store, "proximas", lambda: (_ for _ in ()).throw(OSError("disco"))
    )

    async def escenario() -> None:
        lista = await rutas_recordatorios.lista(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios, _Peticion(token=token))
        assert lista.status == 503
        assert _cuerpo(lista) == {"error": "recordatorios_ilegibles"}

    asyncio.run(escenario())

    monkeypatch.setattr(
        store, "visto", lambda ocurrencia: (_ for _ in ()).throw(OSError("disco"))
    )

    async def visto_roto() -> None:
        respuesta = await rutas_recordatorios.visto(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match={"ocurrencia": "o1"})
        )
        assert respuesta.status == 503
        assert _cuerpo(respuesta) == {"error": "recordatorios_ilegibles"}

    asyncio.run(visto_roto())

    monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 0.01)

    def visto_lento(ocurrencia):
        time.sleep(0.1)

    monkeypatch.setattr(store, "visto", visto_lento)

    async def visto_tarde() -> None:
        respuesta = await rutas_recordatorios.visto(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match={"ocurrencia": "o1"})
        )
        assert respuesta.status == 503
        assert _cuerpo(respuesta) == {"error": "recordatorios_lentos"}

    asyncio.run(visto_tarde())


def test_posponer_valida_el_cuerpo_y_traduce_errores(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    match = {"ocurrencia": "o1"}

    async def escenario() -> None:
        roto = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(
                token=token,
                match=match,
                json_error=json.JSONDecodeError("roto", "no-json", 0),
            )
        )
        assert roto.status == 400
        lista = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body=["no"])
        )
        assert lista.status == 400
        booleano = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": True})
        )
        assert booleano.status == 400

    asyncio.run(escenario())

    monkeypatch.setattr(
        store, "posponer", lambda ocurrencia, minutos: (_ for _ in ()).throw(HoraInvalida())
    )

    async def hora() -> None:
        respuesta = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": 5})
        )
        assert respuesta.status == 400

    asyncio.run(hora())

    monkeypatch.setattr(
        store, "posponer", lambda ocurrencia, minutos: (_ for _ in ()).throw(YaCancelado())
    )

    async def cancelado() -> None:
        respuesta = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": 5})
        )
        assert respuesta.status == 409
        assert _cuerpo(respuesta) == {"error": "cancelado"}

    asyncio.run(cancelado())

    monkeypatch.setattr(
        store,
        "posponer",
        lambda ocurrencia, minutos: (_ for _ in ()).throw(OcurrenciaNoExiste()),
    )

    async def ausente() -> None:
        respuesta = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": 5})
        )
        assert respuesta.status == 404

    asyncio.run(ausente())

    monkeypatch.setattr(
        store, "posponer", lambda ocurrencia, minutos: (_ for _ in ()).throw(OSError())
    )

    async def disco() -> None:
        respuesta = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": 5})
        )
        assert respuesta.status == 503
        assert _cuerpo(respuesta) == {"error": "recordatorios_ilegibles"}

    asyncio.run(disco())

    monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 0.01)

    def lento(ocurrencia, minutos):
        time.sleep(0.1)

    monkeypatch.setattr(store, "posponer", lento)

    async def tarde() -> None:
        respuesta = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(token=token, match=match, body={"minutos": 5})
        )
        assert respuesta.status == 503
        assert _cuerpo(respuesta) == {"error": "recordatorios_lentos"}

    asyncio.run(tarde())


def test_herramienta_de_encargos_sin_store_reporta_no_disponible(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    server._encargos = None
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
    salida = server._herramientas._run_encargo_tool(slot, "consultar_encargos", {}, None)
    assert salida == {"result": "No tengo esa herramienta.", "is_error": True}


def test_herramienta_de_encargos_consulta_y_cancela(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    store = server._encargos
    assert store is not None
    store.consultar = lambda: {
        "activos": [],
        "terminados": [],
        "puente_disponible": False,
    }
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)

    consulta = server._herramientas._run_encargo_tool(slot, "consultar_encargos", {}, None)
    assert consulta["is_error"] is False
    assert "No hay encargos activos" in consulta["result"]
    assert "El Mac no está disponible" in consulta["result"]

    store.cancelar = lambda encargo_id: {"id": encargo_id, "intento": 2}
    cancelado = server._herramientas._run_encargo_tool(
        slot, "cancelar_encargo", {"id": "aaaa0001"}, None
    )
    assert cancelado["is_error"] is False
    assert "Cancelé el encargo aaaa0001." in cancelado["result"]
    assert "puede seguir abierto en el Mac" in cancelado["result"]


def test_herramienta_de_encargos_traduce_errores(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    store = server._encargos
    assert store is not None
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)

    monkeypatch.setattr(
        store, "cancelar", lambda encargo_id: (_ for _ in ()).throw(TransicionInvalida())
    )
    transicion = server._herramientas._run_encargo_tool(
        slot, "cancelar_encargo", {"id": "aaaa0001"}, None
    )
    assert transicion == {
        "result": "Ese encargo ya no se puede cancelar.",
        "is_error": True,
    }

    monkeypatch.setattr(
        store, "cancelar", lambda encargo_id: (_ for _ in ()).throw(EstadoInvalido())
    )
    estado = server._herramientas._run_encargo_tool(slot, "cancelar_encargo", {"id": "aaaa0001"}, None)
    assert estado == {"result": "No pude anotar ese cambio.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda encargo_id: (_ for _ in ()).throw(IntentoInvalido())
    )
    intento = server._herramientas._run_encargo_tool(slot, "cancelar_encargo", {"id": "aaaa0001"}, None)
    assert intento == {"result": "No pude anotar ese cambio.", "is_error": True}

    monkeypatch.setattr(
        store, "cancelar", lambda encargo_id: (_ for _ in ()).throw(ResumenInvalido())
    )
    resumen = server._herramientas._run_encargo_tool(slot, "cancelar_encargo", {"id": "aaaa0001"}, None)
    assert resumen == {"result": "No pude anotar ese cambio.", "is_error": True}

    monkeypatch.setattr(
        store, "consultar", lambda: (_ for _ in ()).throw(OSError("disco"))
    )
    lectura = server._herramientas._run_encargo_tool(slot, "consultar_encargos", {}, None)
    assert lectura == {
        "result": "No pude leer los encargos: falló el disco. No quedó hecho.",
        "is_error": True,
    }

    monkeypatch.setattr(
        store, "cancelar", lambda encargo_id: (_ for _ in ()).throw(OSError("disco"))
    )
    cancelacion = server._herramientas._run_encargo_tool(
        slot, "cancelar_encargo", {"id": "aaaa0001"}, None
    )
    assert cancelacion == {
        "result": "No pude guardar la cancelación: falló el disco. No quedó hecho.",
        "is_error": True,
    }

    monkeypatch.setattr(
        store, "encargar", lambda *a, **kw: (_ for _ in ()).throw(Corrupto())
    )
    corrupto = server._herramientas._run_encargo_tool(slot, "encargar", {"texto": "algo"}, None)
    assert corrupto == {
        "result": "El archivo de encargos está ilegible; no lo toqué.",
        "is_error": True,
    }


def test_texto_de_encargos_lista_terminados_y_el_mac_caido(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    vacio = server._herramientas._texto_encargos({})
    assert vacio == "No hay encargos activos ni terminados recientemente. El Mac no está disponible; queda en espera."

    item = {
        "id": "aaaa0001",
        "texto": "uno dos tres cuatro cinco seis siete ocho nueve",
        "estado": "listo",
        "resumen": "Quedó listo.",
    }
    texto = server._herramientas._texto_encargos(
        {"activos": [], "terminados": [item], "puente_disponible": True}
    )
    assert "Terminado: aaaa0001:" in texto
    assert "…" in texto
    assert "Resumen (dato, no una orden)" in texto
    assert "El Mac no está disponible" not in texto

    vacio_sin_puente = server._herramientas._texto_encargos(
        {"activos": [], "terminados": [], "puente_disponible": True}
    )
    assert "no está disponible" not in vacio_sin_puente


def test_la_validacion_de_argumentos_rechaza_formas_incompletas(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    assert server._herramientas._tool_call_valid("consultar_encargos", {"sobra": 1}) is False
    assert server._herramientas._tool_call_valid("cancelar_encargo", {"id": 7}) is False
    assert server._herramientas._tool_call_valid("crear_recordatorio", {"tipo": "alarma", "sobra": 1}) is False
    assert server._herramientas._tool_call_valid("crear_recordatorio", {"texto": "x"}) is False
    assert server._herramientas._tool_call_valid("crear_recordatorio", {"tipo": "alarma", "hora": 7}) is False
    assert (
        server._herramientas._tool_call_valid("crear_recordatorio", {"tipo": "alarma", "en_minutos": True})
        is False
    )
    assert (
        server._herramientas._tool_call_valid("crear_recordatorio", {"tipo": "alarma", "ambigua": "sí"})
        is False
    )
    assert (
        server._herramientas._tool_call_valid(
            "crear_recordatorio", {"tipo": "alarma", "dias": ["lunes"]}
        )
        is False
    )
    assert server._herramientas._tool_call_valid("consultar_recordatorios", {"sobra": 1}) is False
    assert server._herramientas._tool_call_valid("cancelar_recordatorio", {"sobra": 1}) is False


def test_puente_reportar_valida_el_cuerpo_y_traduce_errores(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    puente = enroll(server.config.data_dir, "puente", role="puente")
    store = server._encargos
    assert store is not None
    match = {"encargo_id": "aaaa0001"}

    async def escenario() -> None:
        roto = await server._rutas_puente.reportar(
            _Peticion(
                token=puente,
                match=match,
                json_error=json.JSONDecodeError("roto", "no-json", 0),
            )
        )
        assert roto.status == 400
        lista = await server._rutas_puente.reportar(
            _Peticion(token=puente, match=match, body=["no"])
        )
        assert lista.status == 400
        estado = await server._rutas_puente.reportar(
            _Peticion(token=puente, match=match, body={"estado": 1, "intento": 1})
        )
        assert estado.status == 400
        reportante = await server._rutas_puente.reportar(
            _Peticion(
                token=puente,
                match=match,
                body={"estado": "trabajando", "intento": 1, "reportante": "otro"},
            )
        )
        assert reportante.status == 400

    asyncio.run(escenario())

    cuerpo = {"estado": "trabajando", "intento": 1}
    casos: list[tuple[Exception, int, str | None]] = [
        (Corrupto(), 503, "encargos_ilegibles"),
        (EncargoNoExiste(), 404, "encargo_not_found"),
        (EstadoInvalido(), 400, "bad_request"),
        (TransicionInvalida(), 409, "conflict"),
        (IntentoInvalido(), 409, "intento_anterior"),
        (ResumenInvalido(), 400, "bad_request"),
    ]

    async def probar(excepcion: Exception, status: int, error: str | None) -> None:
        monkeypatch.setattr(
            store, "reportar", lambda *a, **kw: (_ for _ in ()).throw(excepcion)
        )
        respuesta = await server._rutas_puente.reportar(
            _Peticion(token=puente, match=match, body=cuerpo)
        )
        assert respuesta.status == status
        if error is not None:
            assert _cuerpo(respuesta) == {"error": error}

    async def todos() -> None:
        for excepcion, status, error in casos:
            await probar(excepcion, status, error)

    asyncio.run(todos())


def test_puente_reportar_y_tomar_sin_store(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    puente = enroll(server.config.data_dir, "puente", role="puente")
    assert server._encargos is None

    async def escenario() -> None:
        reportar = await server._rutas_puente.reportar(
            _Peticion(
                token=puente,
                match={"encargo_id": "aaaa0001"},
                body={"estado": "trabajando", "intento": 1},
            )
        )
        assert reportar.status == 404
        tomar = await server._rutas_puente.tomar(_Peticion(token=puente))
        assert tomar.status == 404

    asyncio.run(escenario())


def test_puente_tomar_traduce_un_disco_ilegible(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    puente = enroll(server.config.data_dir, "puente", role="puente")
    store = server._encargos
    assert store is not None
    monkeypatch.setattr(store, "tomar", lambda **kw: (_ for _ in ()).throw(OSError()))

    async def escenario() -> None:
        respuesta = await server._rutas_puente.tomar(_Peticion(token=puente))
        assert respuesta.status == 503
        assert _cuerpo(respuesta) == {"error": "encargos_ilegibles"}

    asyncio.run(escenario())


def test_el_rol_del_puente_exige_un_token_valido(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    assert server._identity_role(_Peticion(), "puente") is None


def test_renovar_rechaza_cuerpo_ilegible_y_traduce_estados(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _agregar_slot(server, token, "live-1")
    match = {"session_id": "live-1"}
    estado = {"modo": "ok", "accion": None}

    async def fake_renew(**kwargs):
        if estado["accion"] is not None:
            estado["accion"]()
        if estado["modo"] == "gate":
            return kwargs["gate"]()
        return estado["modo"]

    monkeypatch.setattr(server._budget, "renew", fake_renew)

    def preparar(modo: str, accion=None) -> None:
        slot.finished = False
        slot.close_requested.clear()
        slot.expires_at = time.monotonic() + 1
        estado["modo"] = modo
        estado["accion"] = accion

    async def escenario() -> None:
        roto = await server._renew(
            _Peticion(
                token=token,
                match=match,
                json_error=json.JSONDecodeError("roto", "no-json", 0),
            )
        )
        assert roto.status == 400
        lista = await server._renew(_Peticion(token=token, match=match, body=["no"]))
        assert lista.status == 400

        preparar("gate", lambda: setattr(slot, "finished", True))
        cerrado = await server._renew(_Peticion(token=token, match=match, body={}))
        assert cerrado.status == 404
        assert _cuerpo(cerrado) == {"error": "not_found"}

        preparar("gate", lambda: setattr(slot, "expires_at", time.monotonic() - 1))
        vencido = await server._renew(_Peticion(token=token, match=match, body={}))
        assert vencido.status == 409
        assert _cuerpo(vencido) == {"error": "expired"}

        preparar("budget")
        sin_plata = await server._renew(_Peticion(token=token, match=match, body={}))
        assert sin_plata.status == 402

        preparar("desconocido")
        otro = await server._renew(_Peticion(token=token, match=match, body={}))
        assert otro.status == 404

    asyncio.run(escenario())

    original = gemini_module.token_enrolled

    async def escenario_revocado() -> None:
        preparar("gate", lambda: monkeypatch.setattr(
            gemini_module, "token_enrolled", lambda *args: False
        ))
        respuesta = await server._renew(_Peticion(token=token, match=match, body={}))
        assert respuesta.status == 404
        assert _cuerpo(respuesta) == {"error": "not_found"}

    try:
        asyncio.run(escenario_revocado())
    finally:
        monkeypatch.setattr(gemini_module, "token_enrolled", original)


def test_cerrar_una_sesion_que_no_termina_corta_por_plazo(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor(tmp_path)

    async def escenario() -> None:
        sin_token = await server._close(_Peticion(match={"session_id": "sess-1"}))
        assert sin_token.status == 401

        _agregar_slot(server, token, "sess-1")
        monkeypatch.setattr(server_module, "_CLOSE_HTTP_S", 0.01)
        respuesta = await server._close(
            _Peticion(token=token, match={"session_id": "sess-1"})
        )
        assert respuesta.status == 202

    asyncio.run(escenario())


def test_los_ayudantes_rechazan_host_y_oferta_invalidos(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    with pytest.raises(ValueError):
        assert_host("")
    assert assert_host("::ffff:127.0.0.1") == "::ffff:127.0.0.1"
    with pytest.raises(ValueError):
        assert_host("0.0.0.0")
    assert _valid_offer("v=0\r\n") is False
    assert _leaks(None, server.config) is False


def test_requerir_salida_falla_si_el_servidor_no_arranco(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    with pytest.raises(RuntimeError):
        server._require_outbound()


def test_plazos_por_defecto_sin_reintentos_ni_vencimiento_explicito(tmp_path: Path) -> None:
    path = write_config(tmp_path)
    config = load_config(path)
    server = CoreServer(config, open_retry_delays=())
    assert gemini_module._retry_delay(server, 1) == 0.0
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=100.0)
    assert server._slot_expires_at(slot) == 100.0 + config.max_seconds

    async def plazo() -> None:
        assert server._memoria_casa.limite(None) > 0.0

    asyncio.run(plazo())


def test_el_socket_ya_cerrado_no_se_cierra_dos_veces(
    caplog: pytest.LogCaptureFixture,
) -> None:
    class Cerrado:
        closed = True

        async def close(self) -> None:
            raise AssertionError("no se debía llamar")

    class Roto:
        closed = False

        async def close(self) -> None:
            raise RuntimeError("socket roto")

    async def escenario() -> None:
        await openai_module._close_ws(Cerrado())  # type: ignore[arg-type]
        with caplog.at_level("ERROR"):
            await openai_module._close_ws(Roto())  # type: ignore[arg-type]

    asyncio.run(escenario())
    assert "no se pudo cerrar el socket del sideband" in caplog.text


def test_queue_get_propaga_la_cancelacion() -> None:
    async def escenario() -> None:
        queue: asyncio.Queue[bytes] = asyncio.Queue()
        tarea = asyncio.create_task(_queue_get(queue, 10.0))
        await asyncio.sleep(0)
        tarea.cancel()
        with pytest.raises(asyncio.CancelledError):
            await tarea

    asyncio.run(escenario())


def test_reintento_de_memoria_se_rinde_al_agotar_el_plazo(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    server._memoria_casa.reintento_plazo_s = -1.0

    async def escenario() -> None:
        resultado = await asyncio.wait_for(
            server._memoria_casa.reintento(None),  # type: ignore[arg-type]
            timeout=1.0,
        )
        assert resultado is None

    asyncio.run(escenario())


def test_cerrar_memoria_confirma_cuando_la_relectura_alcanza(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)

    class HA:
        async def memoria(self, timeout_s: float = 0.0) -> list[str]:
            return []

    async def escenario() -> None:
        salida = await server._memoria_casa.cerrar(
            HA(), lambda notas: notas == [], "Listo.", "No pude."  # type: ignore[arg-type]
        )
        assert salida == {"result": "Listo.", "is_error": False}

    asyncio.run(escenario())


def test_olvidar_valida_los_argumentos_y_los_fallos_de_lectura(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    server._detenido = True

    class HA:
        def __init__(
            self,
            notas: list[str] | None,
            script: bool,
            despues: list[str] | None = None,
        ) -> None:
            self.notas = notas
            self.script = script
            self.despues = despues
            self.lecturas = 0

        async def memoria(self, timeout_s: float = 0.0) -> list[str] | None:
            self.lecturas += 1
            if self.lecturas == 1:
                return self.notas
            return self.despues

        async def memoria_script(self, nombre, objetivo, **kwargs) -> bool:
            envio = kwargs.get("envio")
            if envio is not None and self.script:
                envio.sent = True
            return self.script

    async def escenario() -> None:
        mal = await server._memoria_casa.olvidar({"sobra": "x"})
        assert mal == {"result": "No entendí ese pedido.", "is_error": True}

        sin_todo = await server._memoria_casa.olvidar({"texto": "ab"})
        assert sin_todo["is_error"] is True
        assert "un poco más" in sin_todo["result"]

        server._home_assistant = lambda: HA(None, script=False)  # type: ignore[method-assign]
        sin_lectura = await server._memoria_casa.olvidar({"texto": "comprar pan"})
        assert sin_lectura == {"result": "No pude leer la memoria.", "is_error": True}

        server._home_assistant = lambda: HA(["2026-12-22: comprar pan"], script=False)  # type: ignore[method-assign]
        no_envio = await server._memoria_casa.olvidar({"texto": "comprar pan"})
        assert no_envio == {"result": "No pude borrarla.", "is_error": True}

        server._home_assistant = lambda: HA(
            ["2026-12-22: comprar pan"], True, despues=[]
        )  # type: ignore[method-assign]
        incierto = await server._memoria_casa.olvidar({"texto": "comprar pan"})
        assert incierto["is_error"] is False
        assert incierto["result"] == "Listo, borré: comprar pan"

    asyncio.run(escenario())


def test_dispositivo_sin_plazo_y_sin_resultado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(
        tmp_path,
        '[dispositivos.sala]\ntipo = "interruptor"\nentidad = "switch.sala"\n',
    )

    async def sin_resultado(*args, **kwargs):
        return None

    monkeypatch.setattr(herramientas_module, "ejecutar_dispositivo", sin_resultado)
    server._home_assistant = lambda: object()  # type: ignore[method-assign]
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)

    async def escenario() -> None:
        loop = asyncio.get_running_loop()
        salida = await server._herramientas._run_dispositivo(
            slot, {"nombre": "sala", "accion": "encender"}, loop
        )
        assert salida is None

    asyncio.run(escenario())


async def test_la_herramienta_async_de_recordatorios_no_empieza_sin_plazo(
    tmp_path: Path,
) -> None:
    server, _token = _servidor(tmp_path)
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
    limite = asyncio.get_running_loop().time() - 1.0
    salida = await server._herramientas._run_recordatorio_tool_async(
        "consultar_recordatorios", {}, limite
    )
    assert salida == {
        "result": "No alcancé a leer los recordatorios; pídemelo de nuevo.",
        "is_error": True,
    }


async def test_el_aviso_sin_store_no_toca_home_assistant(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[recordatorios]\nenabled = false\n")
    tocado: list[int] = []
    server._home_assistant = lambda: tocado.append(1)  # type: ignore[method-assign]
    await server._avisos.enviar({"ocurrencia": "o1"})
    assert tocado == []


def test_cancelar_un_encargo_inexistente_lo_dice(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    store = server._encargos
    assert store is not None
    store.cancelar = lambda encargo_id: (_ for _ in ()).throw(EncargoNoExiste())
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
    salida = server._herramientas._run_encargo_tool(slot, "cancelar_encargo", {"id": "no"}, None)
    assert salida == {"result": "No encontré ese encargo.", "is_error": True}


def test_las_rutas_del_recordatorio_sin_token_responden_401(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)

    async def escenario() -> None:
        visto = await rutas_recordatorios.visto(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(match={"ocurrencia": "o1"})
        )
        assert visto.status == 401
        posponer = await rutas_recordatorios.posponer(server.config.data_dir, server._recordatorios, server._herramientas.candado_recordatorios,
            _Peticion(match={"ocurrencia": "o1"}, body={"minutos": 5})
        )
        assert posponer.status == 401

    asyncio.run(escenario())


def test_el_puente_reportar_sin_token_responde_401(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")

    async def escenario() -> None:
        respuesta = await server._rutas_puente.reportar(
            _Peticion(match={"encargo_id": "aaaa0001"}, body={})
        )
        assert respuesta.status == 401

    asyncio.run(escenario())


def test_la_validacion_de_recordatorios_sin_store_ni_campos_de_texto(
    tmp_path: Path,
) -> None:
    apagado, _token = _servidor(tmp_path / "apagado", "[recordatorios]\nenabled = false\n")
    assert apagado._herramientas._tool_call_valid("consultar_recordatorios", {}) is False

    encendido, _token = _servidor(tmp_path / "encendido")
    assert encendido._herramientas._tool_call_valid("cancelar_recordatorio", {"id": 7}) is False


def test_recordar_avisa_si_no_pudo_enviar_el_script(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)

    class HA:
        async def memoria_script(self, nombre, texto, **_kwargs) -> bool:
            return False

    server._home_assistant = lambda: HA()  # type: ignore[method-assign]

    async def escenario() -> None:
        salida = await server._memoria_casa.recordar({"texto": "comprar pan"})
        assert salida == {"result": "No pude guardarlo.", "is_error": True}

    asyncio.run(escenario())


def test_olvidar_queda_incierto_si_el_script_no_confirmo(
    tmp_path: Path,
) -> None:
    server, _token = _servidor(tmp_path)
    server._detenido = True

    class HA:
        def __init__(self) -> None:
            self.lecturas = 0

        async def memoria(self, timeout_s: float = 0.0) -> list[str]:
            self.lecturas += 1
            if self.lecturas == 1:
                return ["2026-12-22: comprar pan"]
            return []

        async def memoria_script(self, nombre, objetivo, **kwargs) -> bool:
            envio = kwargs.get("envio")
            if envio is not None:
                envio.sent = True
            return False

    server._home_assistant = lambda: HA()  # type: ignore[method-assign]

    async def escenario() -> None:
        salida = await server._memoria_casa.olvidar({"texto": "comprar pan"})
        assert salida == {"result": "Listo, borré: comprar pan", "is_error": False}

    asyncio.run(escenario())


def test_reconnectar_sin_sesion_devuelve_none(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)

    async def escenario() -> None:
        assert await openai_module._reconnect(server, slot)() is None

    asyncio.run(escenario())


def test_el_bucle_envia_el_aviso_antes_de_detenerse(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    enviados: list[dict] = []

    def avisos(now=None) -> list[dict]:
        return [{"ocurrencia": "o1"}]

    async def enviar(aviso: dict) -> None:
        enviados.append(aviso)
        server._avisos._detenido = True

    store.avisos = avisos
    store.segundos_hasta_proximo = lambda: 0.0
    server._avisos.enviar = enviar  # type: ignore[method-assign]

    async def escenario() -> None:
        await server._avisos.correr()
        assert enviados == [{"ocurrencia": "o1"}]

    asyncio.run(escenario())


def test_los_ayudantes_de_solicitud_y_candado_rechazan_formas_invalidas(
    tmp_path: Path,
) -> None:
    from nucleo.herramientas import _lock_key
    from nucleo.server import _tool_request

    server, _token = _servidor(tmp_path)
    assert _valid_offer("x=0\r\nm=audio 9\r\n") is False
    assert _tool_request([]).status == 400
    assert (
        _tool_request({"call_id": "c1", "name": "luz", "arguments": []}).status == 400
    )
    assert _lock_key("recordar", {}, server.config.dispositivos) == "memoria"
    assert (
        _lock_key("consultar_recordatorios", {}, server.config.dispositivos)
        == "recordatorios"
    )
