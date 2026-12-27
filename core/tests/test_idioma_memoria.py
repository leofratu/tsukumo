"""Área `memoria`: lo que la dorada no fija, byte a byte."""

from __future__ import annotations

import asyncio
from dataclasses import fields, replace

import pytest

from nucleo import idiomas
from nucleo.memoria import Memoria, memoria_instruccion
from nucleo.memoria_casa import MemoriaCasa
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)


class _SinLectura:
    async def memoria(self, timeout_s=None):
        return None


def _casa(ha, *, memoria=None, detenido: bool = True) -> MemoriaCasa:
    return MemoriaCasa(
        home_assistant=lambda: ha,
        memoria=lambda: memoria,
        preparador=lambda: None,
        detenido=lambda: detenido,
    )


async def test_olvidar_sin_poder_leer_dice_lo_mismo() -> None:
    assert await _casa(_SinLectura()).olvidar({"texto": "riego"}) == {
        "result": "No pude leer la memoria.",
        "is_error": True,
    }


async def test_confirmar_no_duerme_cuando_el_plazo_ya_vencio(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    loop = asyncio.get_running_loop()
    ahora = [100.0]
    dormido: list[float] = []

    async def dormir(segundos: float) -> None:
        dormido.append(segundos)
        ahora[0] += segundos

    class _Lenta:
        async def memoria(self, timeout_s=None):
            ahora[0] += 0.2
            return ["otra nota"]

    monkeypatch.setattr(loop, "time", lambda: ahora[0])
    monkeypatch.setattr(asyncio, "sleep", dormir)
    ha = _Lenta()
    casa = _casa(ha)

    assert await casa.confirmar(ha, lambda notas: False, limite=100.05) == (
        False,
        ["otra nota"],
    )
    assert dormido == []


class _Notas:
    """HA de mentira: `manda` dice si la orden sale; `aplica`, si se ve el cambio."""

    def __init__(self, notas: list[str] | None, *, manda: bool = True, aplica: bool = True) -> None:
        self.notas, self.manda, self.aplica = notas, manda, aplica

    async def memoria(self, timeout_s=None):
        return None if self.notas is None else list(self.notas)

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        envio.sent = self.manda
        if self.manda and self.aplica:
            if script == "asistente_recordar":
                self.notas.append(texto)
            else:
                self.notas.remove(texto)
        return self.manda and self.aplica


class _FallaEn:
    """Borra todo menos el intento número `falla`, que no sale."""

    def __init__(self, notas: list[str], falla: int) -> None:
        self.notas = list(notas)
        self.falla = falla
        self.intentos = 0

    async def memoria(self, timeout_s=None):
        return list(self.notas)

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        self.intentos += 1
        if self.intentos == self.falla:
            return False
        envio.sent = True
        self.notas.remove(texto)
        return True


@pytest.mark.parametrize(
    ("cuantas", "dicho"),
    [
        (1, "Borré una nota, pero no pude borrarlas todas."),
        (2, "Borré dos notas, pero no pude borrarlas todas."),
    ],
)
async def test_olvidar_a_medias_dice_cuantas_borro(cuantas: int, dicho: str) -> None:
    notas = [f"2026-01-0{indice + 1}: nota repetida" for indice in range(cuantas + 1)]
    casa = _casa(_FallaEn(notas, falla=cuantas + 1))
    casa.envio_min_s = 0.0

    assert await casa.olvidar({"texto": "nota repetida"}) == {
        "result": dicho,
        "is_error": True,
    }


class _BorraIguales(_FallaEn):
    """Cada envío borra todas las copias idénticas, como el script de HA."""

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        self.intentos += 1
        if self.intentos == self.falla:
            return False
        envio.sent = True
        self.notas = [nota for nota in self.notas if nota != texto]
        return True


async def test_olvidar_a_medias_cuenta_cada_copia_identica_borrada() -> None:
    repetida = "2026-01-01: Ana vive en Viña"
    otra = "2026-01-02: Ana vive en Viña"
    casa = _casa(_BorraIguales([repetida, repetida, otra], falla=2))
    casa.envio_min_s = 0.0

    assert await casa.olvidar({"texto": "Ana vive en Viña"}) == {
        "result": "Borré dos notas, pero no pude borrarlas todas.",
        "is_error": True,
    }


class _AceptaSinAplicar:
    """El primer borrado lo acepta HA pero la nota sigue; el segundo ni sale."""

    def __init__(self, notas: list[str]) -> None:
        self.notas = list(notas)
        self.intentos = 0

    async def memoria(self, timeout_s=None):
        return list(self.notas)

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        self.intentos += 1
        if self.intentos == 1:
            envio.sent = True
            return True
        return False


async def test_olvidar_parcial_no_dice_que_borro_si_la_nota_sigue() -> None:
    notas = ["2026-01-01: nota repetida", "2026-01-02: nota repetida"]
    ha = _AceptaSinAplicar(notas)
    casa = _casa(ha, detenido=False)
    casa.envio_min_s = 0.0
    casa.reintento_s = 60.0
    loop = asyncio.get_running_loop()
    try:
        salida = await casa.olvidar(
            {"texto": "nota repetida"}, deadline=loop.time() + 0.25
        )
        assert salida == {
            "result": "No pude confirmar que se borró.",
            "is_error": True,
        }
        assert len(casa.reintentos) == 1
        assert ha.intentos == 2
    finally:
        await casa.parar()


async def test_olvidar_tres_notas_falla_la_segunda_dice_una_borrada() -> None:
    notas = [
        "2026-01-01: nota repetida",
        "2026-01-02: nota repetida",
        "2026-01-03: nota repetida",
    ]
    ha = _FallaEn(notas, falla=2)
    casa = _casa(ha)
    casa.envio_min_s = 0.0

    assert await casa.olvidar({"texto": "nota repetida"}) == {
        "result": "Borré una nota, pero no pude borrarlas todas.",
        "is_error": True,
    }
    assert ha.intentos == 2
    assert ha.notas == notas[1:]


async def test_olvidar_parcial_confirma_con_la_nota_exacta_entre_fechas() -> None:
    notas = ["2026-01-01: Ana vive en Viña", "2026-01-02: Ana vive en Viña"]
    ha = _FallaEn(notas, falla=2)
    casa = _casa(ha)
    casa.envio_min_s = 0.0

    assert await casa.olvidar({"texto": "Ana vive en Viña"}) == {
        "result": "Borré una nota, pero no pude borrarlas todas.",
        "is_error": True,
    }
    assert ha.notas == ["2026-01-02: Ana vive en Viña"]


async def test_olvidar_parcial_confirmado_actualiza_las_notas_conocidas() -> None:
    notas = ["2026-01-01: nota repetida", "2026-01-02: nota repetida"]
    ha = _FallaEn(notas, falla=2)
    memoria = Memoria(lambda: ha)
    memoria.actualizar(notas)
    casa = _casa(ha, memoria=memoria)
    casa.envio_min_s = 0.0

    assert await casa.olvidar({"texto": "nota repetida"}) == {
        "result": "Borré una nota, pero no pude borrarlas todas.",
        "is_error": True,
    }
    assert memoria.notas == ["2026-01-02: nota repetida"]


class _RevocaEnLectura(_FallaEn):
    """Al releer para confirmar, el permiso ya no está."""

    def __init__(self, notas: list[str]) -> None:
        super().__init__(notas, falla=2)
        self.lecturas = 0
        self.revocado = False

    async def memoria(self, timeout_s=None):
        self.lecturas += 1
        if self.lecturas >= 2:
            self.revocado = True
        return list(self.notas)


async def test_olvidar_parcial_corta_si_revocan_el_permiso_al_releer() -> None:
    notas = ["2026-01-01: nota repetida", "2026-01-02: nota repetida"]
    ha = _RevocaEnLectura(notas)
    casa = _casa(ha, detenido=False)
    casa.envio_min_s = 0.0
    casa.reintento_s = 60.0
    try:
        salida = await casa.olvidar(
            {"texto": "nota repetida"}, permitido=lambda: not ha.revocado
        )
        assert salida is None
        assert len(casa.reintentos) == 1
    finally:
        await casa.parar()


class _CarreraAlReleer(_FallaEn):
    """El segundo borrado falla tarde y, al releer, otra operación cambia Memoria."""

    def __init__(self, notas: list[str], memoria: Memoria) -> None:
        super().__init__(notas, falla=2)
        self.mem = memoria
        self.lecturas = 0

    async def memoria(self, timeout_s=None):
        self.lecturas += 1
        if self.lecturas == 2:
            self.mem.actualizar(
                ["2026-01-02: nota repetida", "2026-01-03: nota nueva"]
            )
        return list(self.notas)

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        self.intentos += 1
        if self.intentos == 2:
            await asyncio.sleep(0.08)
            return False
        envio.sent = True
        self.notas.remove(texto)
        return True


async def test_olvidar_parcial_no_pisa_un_cambio_nuevo_al_releer() -> None:
    notas = ["2026-01-01: nota repetida", "2026-01-02: nota repetida"]
    memoria = Memoria(lambda: None)
    memoria.actualizar(notas)
    ha = _CarreraAlReleer(notas, memoria)
    casa = _casa(ha, memoria=memoria)
    casa.envio_min_s = 0.0
    loop = asyncio.get_running_loop()

    assert await casa.olvidar(
        {"texto": "nota repetida"}, deadline=loop.time() + 0.05
    ) == {"result": "Borré una nota, pero no pude borrarlas todas.", "is_error": True}
    assert memoria.notas == ["2026-01-02: nota repetida", "2026-01-03: nota nueva"]


class _LentoEnPrimero(_FallaEn):
    """El primer borrado aplica pero tarda hasta dejar sin tiempo al segundo."""

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        self.intentos += 1
        if self.intentos == 1:
            await asyncio.sleep(0.15)
            envio.sent = True
            self.notas.remove(texto)
            return True
        return False


async def test_olvidar_parcial_si_se_acaba_el_tiempo_entre_borrados() -> None:
    notas = ["2026-01-01: nota repetida", "2026-01-02: nota repetida"]
    ha = _LentoEnPrimero(notas, falla=2)
    casa = _casa(ha)
    casa.envio_min_s = 0.2
    loop = asyncio.get_running_loop()

    assert await casa.olvidar(
        {"texto": "nota repetida"}, deadline=loop.time() + 0.25
    ) == {"result": "Borré una nota, pero no pude borrarlas todas.", "is_error": True}
    assert ha.intentos == 1
    assert ha.notas == ["2026-01-02: nota repetida"]


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    casos = [
        ("recordar", {"otra": "x"}, _Notas([])),
        ("recordar", {"texto": ""}, _Notas([])),
        ("recordar", {"texto": "password 1"}, _Notas([])),
        ("recordar", {"texto": "nota"}, _Notas([])),
        ("recordar", {"texto": "nota"}, _Notas([], manda=False)),
        ("recordar", {"texto": "nota"}, _Notas([], aplica=False)),
        ("olvidar", {"otra": "x"}, _Notas([])),
        ("olvidar", {"texto": "a"}, _Notas([])),
        ("olvidar", {"texto": "uno"}, _Notas(None)),
        ("olvidar", {"texto": "uno"}, _Notas(["uno dos", "uno tres"])),
        ("olvidar", {"texto": "uno"}, _Notas([])),
        ("olvidar", {"texto": "uno"}, _Notas(["uno"])),
        ("olvidar", {"texto": "uno"}, _Notas(["uno"], manda=False)),
        ("olvidar", {"texto": "uno"}, _Notas(["uno"], aplica=False)),
        ("olvidar", {"texto": "uno"}, _FallaEn(["uno", "2026-01-02: uno"], falla=2)),
        (
            "olvidar",
            {"texto": "uno"},
            _FallaEn(["uno", "2026-01-02: uno", "2026-01-03: uno"], falla=3),
        ),
    ]
    dicho = []
    for nombre, argumentos, ha in casos:
        casa = _casa(ha)
        casa.envio_min_s = 0.0
        dicho.append((await getattr(casa, nombre)(argumentos))["result"])
    for lugar in ("Lugar", ""):
        for con_casa in (True, False):
            dicho.append(memoria_instruccion(["uno"], lugar, con_casa))

    # Los secretos se interpretan, no se dicen.
    campos = {campo.name for campo in fields(juguete.memoria)} - {"secretos"}
    assert campos_dichos(dicho, "memoria", datos=["Lugar", "uno", "dos", "tres"]) == campos


@pytest.mark.parametrize("elegido", ["es", "zz"])
async def test_no_guarda_los_secretos_de_ningun_idioma_registrado(
    monkeypatch: pytest.MonkeyPatch, elegido: str
) -> None:
    es = idiomas.buscar("es")()
    otro = replace(es, memoria=replace(es.memoria, secretos=("passcodes?",)))
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", lambda: otro)
    idiomas.usar(elegido)
    try:
        for texto in ("el passcode 1", "la clave 1"):
            dicho = await _casa(_Notas([])).recordar({"texto": texto})
            assert dicho == {"result": es.memoria.no_guardo_secreto, "is_error": True}, texto
    finally:
        idiomas.usar("es")
