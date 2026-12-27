"""Avisos de encargos: uno por cada paso a pregunta, terminado o fallido."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
import json
from pathlib import Path
import time

import pytest

from nucleo import avisos as avisos_module
from nucleo import encargos as encargos_module
from nucleo.avisos import Avisos
from nucleo.config import ConfigError, load_config
from nucleo.encargos import Encargos
from nucleo.server import CoreServer

from test_avisos import _Telefono
from test_core import write_config


class _Reloj:
    def __init__(self) -> None:
        self.ahora = 1_800_000_000.0

    def __call__(self) -> float:
        return self.ahora


class _HA:
    def __init__(self) -> None:
        self.mensajes: list[str] = []
        self.entrega = True
        self.error: Exception | None = None
        self.al_enviar: Callable[[], None] = lambda: None

    async def aviso_recordatorio(self, mensaje: str, **_kwargs) -> bool:
        self.mensajes.append(mensaje)
        self.al_enviar()
        if self.error is not None:
            raise self.error
        return self.entrega


class _Banco:
    """Almacén y bucle sobre la misma carpeta; `reiniciar` los rehace desde disco."""

    def __init__(self, tmp_path: Path) -> None:
        self.config = load_config(write_config(tmp_path))
        self.reloj = _Reloj()
        self.ha = _HA()
        self.reiniciar()

    def reiniciar(self) -> None:
        self.store = Encargos(
            self.config.data_dir, clock=self.reloj, espera_s=0, avisar=True
        )
        self.avisos = Avisos(
            self.config,
            lambda: None,
            lambda: self.ha,
            encargos=lambda: self.store,
        )

    def tomado(self, texto: str = "ordena las fotos") -> str:
        encargo, _nuevo = self.store.encargar(texto)
        self.store.tomar()
        return encargo["id"]

    async def ronda(self) -> list[str]:
        """Manda lo que toca y devuelve los mensajes nuevos."""
        antes = len(self.ha.mensajes)
        for aviso in self.store.avisos():
            await self.avisos.enviar_encargo(self.store, aviso)
        return self.ha.mensajes[antes:]


def _disco_lleno(*_args, **_kwargs) -> None:
    raise OSError("disco lleno")


def _reescribir(banco: _Banco, *, sin: tuple[str, ...] = (), **cambios) -> None:
    """Deja el único encargo del archivo como lo habría escrito otra versión."""
    datos = json.loads(banco.store.ruta.read_text(encoding="utf-8"))
    [encargo] = datos["encargos"]
    for campo in sin:
        del encargo[campo]
    encargo.update(cambios)
    banco.store.ruta.write_text(json.dumps(datos), encoding="utf-8")


@pytest.mark.parametrize(
    ("estado", "resumen", "frase"),
    [
        (
            "espera_ok",
            "¿Borro las repetidas?\n" + "x" * 400,
            "El encargo «ordena las fotos» pregunta: ¿Borro las repetidas?\n" + "x" * 400,
        ),
        ("espera_ok", "", "El encargo «ordena las fotos» espera tu respuesta."),
        ("listo", "quedó", "Terminó el encargo «ordena las fotos»."),
        ("fallido", "se cayó", "Falló el encargo «ordena las fotos»."),
    ],
)
async def test_cada_paso_avisa_una_vez(
    tmp_path: Path, estado: str, resumen: str, frase: str
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()

    banco.store.reportar(encargo_id, estado, resumen=resumen)

    assert await banco.ronda() == [frase]
    assert await banco.ronda() == []
    assert banco.store.obtener(encargo_id)["estado"] == estado


async def test_un_pedido_largo_se_nombra_con_un_extracto(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado("revisa\n" + "muy " * 100)

    banco.store.reportar(encargo_id, "listo")

    [mensaje] = await banco.ronda()
    nombre = mensaje.split("«")[1].split("»")[0]
    assert nombre.startswith("revisa muy muy")
    assert nombre.endswith("…")
    assert len(nombre) <= 60


async def test_tomar_trabajar_y_cancelar_no_avisan(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    assert await banco.ronda() == []
    banco.store.reportar(encargo_id, "trabajando")
    assert await banco.ronda() == []
    banco.store.cancelar(encargo_id)
    assert await banco.ronda() == []


async def test_vencer_sin_reporte_avisa_solo_al_fallar(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    for _intento in range(2):
        banco.reloj.ahora += 301
        assert await banco.ronda() == []  # vuelve a la cola
        banco.store.tomar()

    banco.reloj.ahora += 301

    assert await banco.ronda() == ["Puede que haya fallado el encargo «ordena las fotos»."]
    assert banco.store.obtener(encargo_id)["estado"] == "fallido"
    # El chat confirma el fallo: es el mismo estado, no hay segundo aviso.
    banco.store.reportar(encargo_id, "fallido", resumen="se cayó", reportante="chat")
    assert await banco.ronda() == []


async def test_repetir_el_reporte_no_repite_el_aviso(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")
    assert len(await banco.ronda()) == 1

    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")

    assert await banco.ronda() == []


async def test_responder_y_volver_a_preguntar_avisa_de_nuevo(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿uno?")
    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿uno?"]

    banco.store.reportar(encargo_id, "trabajando", reportante="chat")
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿dos?")

    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿dos?"]


async def test_un_aviso_pendiente_sobrevive_al_reinicio_y_no_se_repite(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "listo")
    banco.reiniciar()
    assert await banco.ronda() == ["Terminó el encargo «ordena las fotos»."]

    banco.reiniciar()
    banco.store.reportar(encargo_id, "listo")

    assert await banco.ronda() == []


@pytest.mark.parametrize("falla", ["respuesta", "excepcion"])
async def test_un_envio_fallido_reintenta_sin_tocar_el_encargo(
    tmp_path: Path, falla: str
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    antes = banco.store.reportar(encargo_id, "listo", resumen="quedó")
    if falla == "respuesta":
        banco.ha.entrega = False
    else:
        banco.ha.error = RuntimeError("sin ha")

    for espera in (10, 20, 40, 80, 160, 300, 300):
        assert len(await banco.ronda()) == 1
        assert banco.store.segundos_hasta_aviso() == espera
        banco.reloj.ahora += espera - 1
        banco.reiniciar()
        assert await banco.ronda() == []
        banco.reloj.ahora += 1

    assert banco.store.obtener(encargo_id) == antes
    banco.ha.entrega, banco.ha.error = True, None
    assert len(await banco.ronda()) == 1
    assert await banco.ronda() == []


def test_una_caida_larga_de_ha_no_desborda_la_espera(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "listo")
    [aviso] = banco.store.avisos()

    for _intento in range(1100):
        banco.store.fallar_aviso(encargo_id, aviso["marca"])

    assert banco.store.segundos_hasta_aviso() == 300


async def test_no_se_manda_el_aviso_de_un_estado_que_ya_paso(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")
    [aviso] = banco.store.avisos()
    banco.store.reportar(encargo_id, "trabajando", reportante="chat")

    await banco.avisos.enviar_encargo(banco.store, aviso)

    assert banco.ha.mensajes == []


async def test_el_cambio_durante_el_envio_conserva_su_propio_aviso(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")

    def _termina() -> None:
        banco.ha.al_enviar = lambda: None
        banco.reloj.ahora += 1
        banco.store.reportar(encargo_id, "listo")

    banco.ha.al_enviar = _termina
    await banco.ronda()

    assert await banco.ronda() == ["Terminó el encargo «ordena las fotos»."]


@pytest.mark.parametrize("primera", ["¿uno?", ""])
async def test_una_pregunta_nueva_sin_salir_de_la_espera_avisa(
    tmp_path: Path, primera: str
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen=primera)
    assert len(await banco.ronda()) == 1

    banco.store.reportar(encargo_id, "espera_ok", resumen="¿dos?")

    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿dos?"]
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿dos?")
    assert await banco.ronda() == []


@pytest.mark.parametrize("primera", ["entregada", "fallida", "sin_disco"])
async def test_la_pregunta_que_cambia_en_vuelo_conserva_su_aviso(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, primera: str
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿uno?")
    banco.ha.entrega = primera != "fallida"

    def _cambia() -> None:
        banco.ha.al_enviar = lambda: None
        # El reloj no avanza: las preguntas se distinguen aun en el mismo instante.
        banco.store.reportar(encargo_id, "espera_ok", resumen="¿dos?")
        if primera == "sin_disco":
            monkeypatch.setattr(encargos_module, "write_private", _disco_lleno)

    banco.ha.al_enviar = _cambia
    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿uno?"]
    banco.ha.entrega = True

    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿dos?"]


async def test_una_pregunta_nueva_avisa_sin_fecha_de_estado_guardada(
    tmp_path: Path,
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿uno?")
    _reescribir(banco, sin=("estado_desde", "aviso"))

    banco.store.reportar(encargo_id, "espera_ok", resumen="¿dos?")

    assert await banco.ronda() == ["El encargo «ordena las fotos» pregunta: ¿dos?"]


@pytest.mark.parametrize("estado", ["trabajando", "cancelado", "listo"])
async def test_no_sale_el_aviso_que_dejo_atras_otra_version(
    tmp_path: Path, estado: str
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")
    # Una versión sin avisos cambia el estado y conserva el campo que no conoce.
    _reescribir(banco, estado=estado, estado_desde=banco.reloj.ahora + 5)
    banco.reiniciar()

    assert await banco.ronda() == []


async def test_un_estado_sin_frase_no_se_anuncia_como_fallo(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)

    class _Almacen:
        def aviso_vigente(self, *_clave) -> dict:
            return {
                "id": "a1",
                "marca": "m1",
                "desde": 0.0,
                "texto": "ordena las fotos",
                "estado": "trabajando",
                "resumen": "",
                "dudoso": False,
            }

    await banco.avisos.enviar_encargo(
        _Almacen(), {"id": "a1", "marca": "m1", "desde": 0.0}
    )

    assert banco.ha.mensajes == []


async def test_la_confirmacion_se_guarda_cuando_vuelve_el_disco(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    banco = _Banco(tmp_path)
    banco.store.reportar(banco.tomado(), "listo")
    with monkeypatch.context() as parche:
        parche.setattr(encargos_module, "write_private", _disco_lleno)
        assert len(await banco.ronda()) == 1
        assert await banco.ronda() == []

    assert await banco.ronda() == []
    banco.reiniciar()

    assert await banco.ronda() == []


async def test_cancelar_quita_la_pregunta_pendiente(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿sigo?")

    banco.store.cancelar(encargo_id)

    assert await banco.ronda() == []
    [guardado] = json.loads(banco.store.ruta.read_text(encoding="utf-8"))["encargos"]
    assert "aviso" not in guardado


async def test_parar_cancela_el_bucle_de_encargos(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    banco.avisos.arrancar()
    tarea = banco.avisos.tarea_encargos
    assert tarea is not None
    await asyncio.sleep(0)

    await banco.avisos.parar()

    assert tarea.done()


@pytest.mark.parametrize("entrega", [True, False])
async def test_sin_poder_guardar_no_se_repite_en_seguida(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, entrega: bool
) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "listo")
    banco.ha.entrega = entrega

    monkeypatch.setattr(encargos_module, "write_private", _disco_lleno)

    assert len(await banco.ronda()) == 1
    assert await banco.ronda() == []
    assert banco.store.segundos_hasta_aviso() == (30 if entrega else 10)


async def _correr_una_vuelta(
    banco: _Banco, monkeypatch: pytest.MonkeyPatch
) -> list[float]:
    esperas: list[float] = []

    async def _dormir(segundos: float) -> None:
        esperas.append(segundos)
        raise asyncio.CancelledError

    monkeypatch.setattr(avisos_module.asyncio, "sleep", _dormir)
    with pytest.raises(asyncio.CancelledError):
        await banco.avisos.correr_encargos(banco.store)
    return esperas


async def test_el_bucle_manda_y_duerme_hasta_el_reintento(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    banco = _Banco(tmp_path)
    banco.store.reportar(banco.tomado(), "listo")
    banco.ha.entrega = False

    assert await _correr_una_vuelta(banco, monkeypatch) == [10.0]
    assert len(banco.ha.mensajes) == 1


async def test_un_archivo_ilegible_no_tumba_el_bucle(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    banco = _Banco(tmp_path)
    banco.config.data_dir.mkdir(exist_ok=True)
    banco.store.ruta.write_text("{roto", encoding="utf-8")

    assert await _correr_una_vuelta(banco, monkeypatch) == [30.0]
    assert banco.store.ruta.read_text(encoding="utf-8") == "{roto"


def _config(tmp_path: Path, encargos: str, url: str = "http://127.0.0.1:9") -> Path:
    path = write_config(tmp_path, ha_url=url)
    path.write_text(path.read_text() + f"\n[encargos]\n{encargos}\n")
    return path


async def test_start_manda_lo_pendiente(tmp_path: Path) -> None:
    telefono = await _Telefono().start()
    config = load_config(_config(tmp_path, "enabled = true", telefono.url))
    store = Encargos(config.data_dir, espera_s=0, avisar=True)
    encargo, _nuevo = store.encargar("ordena las fotos", now=time.time() - 60)
    store.reportar(encargo["id"], "listo")
    server = CoreServer(config)
    try:
        await server.start()
        await asyncio.wait_for(telefono.llego.wait(), timeout=5)
        assert telefono.mensajes == ["Terminó el encargo «ordena las fotos»."]
    finally:
        await server.stop()
        await telefono.stop()


def _sin_casa(path: Path) -> Path:
    texto = path.read_text()
    inicio, fin = texto.index("[home_assistant]"), texto.index("[budget]")
    path.write_text(texto[:inicio] + texto[fin:] + "\n[encargos]\nenabled = true\n")
    return path


@pytest.mark.parametrize("apagado", ["en_el_toml", "sin_casa"])
async def test_apagado_o_sin_home_assistant_no_queda_nada_pendiente(
    tmp_path: Path, apagado: str
) -> None:
    if apagado == "en_el_toml":
        path = _config(tmp_path, "enabled = true\navisos = false")
    else:
        path = _sin_casa(write_config(tmp_path, luces=None))
    server = CoreServer(load_config(path))
    try:
        await server.start()
        assert server._avisos.tarea_encargos is None
        encargo, _nuevo = server._encargos.encargar("ordena las fotos")
        server._encargos.reportar(encargo["id"], "listo")
        assert server._encargos.avisos() == []
    finally:
        await server.stop()


def test_los_avisos_de_encargos_vienen_encendidos(tmp_path: Path) -> None:
    assert load_config(_config(tmp_path, "enabled = true")).encargos_avisos is True


def test_avisos_de_encargos_tiene_que_ser_booleano(tmp_path: Path) -> None:
    with pytest.raises(ConfigError, match="encargos.avisos"):
        load_config(_config(tmp_path, 'enabled = true\navisos = "no"'))


async def test_repetir_la_espera_sin_pregunta_no_avisa_de_nuevo(tmp_path: Path) -> None:
    banco = _Banco(tmp_path)
    encargo_id = banco.tomado()
    banco.store.reportar(encargo_id, "espera_ok", resumen="¿uno?")
    assert len(await banco.ronda()) == 1

    banco.store.reportar(encargo_id, "espera_ok", resumen="")

    assert await banco.ronda() == []
