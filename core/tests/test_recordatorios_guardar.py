"""Alta, cancelación, visto y posponer con el disco fallando no dejan rastro."""

from __future__ import annotations

from collections.abc import Callable
from pathlib import Path

import pytest

from nucleo import recordatorios as modulo
from nucleo.recordatorios import Recordatorios


class Reloj:
    def __init__(self) -> None:
        self.ahora = 1_800_000_000.0

    def __call__(self) -> float:
        return self.ahora


class Disco:
    """Escritura que se puede llenar; recuerda lo último que no pudo guardar."""

    def __init__(self, monkeypatch: pytest.MonkeyPatch) -> None:
        self.lleno = False
        self.rechazado: bytes | None = None
        self._escribir = modulo.write_private
        monkeypatch.setattr(modulo, "write_private", self._write)

    def _write(self, ruta: Path, payload: bytes) -> None:
        if self.lleno:
            self.rechazado = payload
            raise OSError(28, "No space left on device")
        self._escribir(ruta, payload)


Operacion = Callable[[], object]


def _sonando(store: Recordatorios, reloj: Reloj) -> str:
    store.crear("alarma", texto="despertar", en_minutos=1)
    reloj.ahora += 60
    [aviso] = store.avisos()
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    return aviso["ocurrencia"]


def _alta(store: Recordatorios, reloj: Reloj) -> Operacion:
    store.crear("recordatorio", texto="regar", en_minutos=30)
    return lambda: store.crear("recordatorio", texto="sacar la basura", en_minutos=10)


def _alta_repetida_con_cambios(store: Recordatorios, reloj: Reloj) -> Operacion:
    _sonando(store, reloj)
    fin_del_sonido = reloj.ahora + 600
    reloj.ahora += 480
    store.crear("recordatorio", texto="regar", en_minutos=30)

    def repetir() -> None:
        # Al repetir el alta la alarma ya se agotó: hay un cambio que guardar.
        # El reloj vuelve atrás para que las consultas no lo guarden por su lado.
        antes, reloj.ahora = reloj.ahora, fin_del_sonido
        try:
            store.crear("recordatorio", texto="regar", en_minutos=30)
        finally:
            reloj.ahora = antes

    return repetir


def _cancelacion(store: Recordatorios, reloj: Reloj) -> Operacion:
    item, _ = store.crear("alarma", texto="despertar", hora="23:00", repeticion="diaria")
    return lambda: store.cancelar(id=item["id"])


def _visto(store: Recordatorios, reloj: Reloj) -> Operacion:
    ocurrencia = _sonando(store, reloj)
    return lambda: store.visto(ocurrencia)


def _visto_de_agotada(store: Recordatorios, reloj: Reloj) -> Operacion:
    ocurrencia = _sonando(store, reloj)
    reloj.ahora += 601
    store.consultar()
    return lambda: store.visto(ocurrencia)


def _posponer(store: Recordatorios, reloj: Reloj) -> Operacion:
    ocurrencia = _sonando(store, reloj)
    return lambda: store.posponer(ocurrencia, 5)


OPERACIONES = [
    _alta,
    _alta_repetida_con_cambios,
    _cancelacion,
    _visto,
    _visto_de_agotada,
    _posponer,
]


@pytest.mark.parametrize("preparar", OPERACIONES)
def test_disco_lleno_deja_el_estado_como_estaba(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, preparar
) -> None:
    reloj = Reloj()
    store = Recordatorios(tmp_path, clock=reloj)
    disco = Disco(monkeypatch)
    operar = preparar(store, reloj)
    vista = store.proximas()
    guardado = store.ruta.read_bytes()

    disco.lleno = True
    with pytest.raises(OSError):
        operar()
    disco.lleno = False

    assert store.proximas() == vista
    assert store.ruta.read_bytes() == guardado


@pytest.mark.parametrize("preparar", OPERACIONES)
def test_disco_lleno_conserva_lo_que_ya_esperaba_en_memoria(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, preparar
) -> None:
    reloj = Reloj()
    store = Recordatorios(tmp_path, clock=reloj)
    disco = Disco(monkeypatch)
    operar = preparar(store, reloj)
    store.crear("temporizador", en_minutos=1, texto="horno")
    reloj.ahora += 60
    aviso = next(a for a in store.avisos() if a["texto"] == "horno")

    # La confirmación no llega al disco y queda pendiente en memoria.
    disco.lleno = True
    with pytest.raises(OSError):
        store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    vista = store.proximas()
    pendiente = disco.rechazado
    with pytest.raises(OSError):
        operar()
    assert store.proximas() == vista
    disco.lleno = False

    assert store.proximas() == vista
    assert store.ruta.read_bytes() == pendiente
