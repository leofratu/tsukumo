"""Pure tests for the TCL frame and its timings."""

from __future__ import annotations

import pytest
from custom_components.tcl_infrared.command import (
    BIT_MARK,
    HEADER,
    OFF_FRAME,
    ONE_SPACE,
    TRAILER,
    ZERO_SPACE,
    TclCommand,
    TclFan,
    TclMode,
    checksum,
)


@pytest.mark.parametrize(
    ("mode", "temperature", "fan", "expected"),
    [
        (TclMode.COOL, 16, TclFan.AUTO, "23cb26010024030f0000000088d3"),
        (TclMode.COOL, 24, TclFan.AUTO, "23cb2601002403070000000088cb"),
        (TclMode.COOL, 21, TclFan.AUTO, "23cb26010024030a0000000088ce"),
    ],
)
def test_frame_vectors(
    mode: TclMode, temperature: int, fan: TclFan, expected: str
) -> None:
    """Real captures are reproduced byte for byte."""
    command = TclCommand(power=True, mode=mode, temperature=temperature, fan=fan)
    assert command.get_raw_timings()
    assert command.frame.hex() == expected


def test_off_frame_is_always_the_same() -> None:
    """Off ignores mode, temperature and fan."""
    for mode in (TclMode.HEAT, TclMode.COOL, TclMode.AUTO):
        for temperature in (16, 24, 30):
            command = TclCommand(power=False, mode=mode, temperature=temperature)
            assert command.frame == OFF_FRAME
            assert command.frame.hex() == "23cb26010020030f0000000088cf"


def test_checksum_covers_the_first_thirteen_bytes() -> None:
    """The last byte is the additive checksum of the other thirteen."""
    frame = TclCommand(power=True, mode=TclMode.HEAT, temperature=30).frame
    assert len(frame) == 14
    assert checksum(frame[:-1]) == frame[-1]


def test_timings_are_227_and_end_positive() -> None:
    """One frame is 227 entries and the emitter adds the final pause."""
    timings = TclCommand(power=True).get_raw_timings()
    assert len(timings) == 227
    assert timings[0] == 3000
    assert timings[1] == HEADER[1]
    assert timings[-1] > 0


def test_bits_are_least_significant_first() -> None:
    """0x23 starts 1,1,0,0,0,1,0,0 with its spaces."""
    timings = TclCommand(
        power=True, mode=TclMode.COOL, temperature=16
    ).get_raw_timings()
    first_byte = timings[2:18]
    assert first_byte == [
        500,
        -1050,
        500,
        -1050,
        500,
        -325,
        500,
        -325,
        500,
        -325,
        500,
        -1050,
        500,
        -325,
        500,
        -325,
    ]


@pytest.mark.parametrize("temperature", [16, 18, 21, 24, 27, 30])
def test_timings_round_trip(temperature: int) -> None:
    """Encoding and decoding gives back the same frame."""
    original = TclCommand(
        power=True, mode=TclMode.HEAT, temperature=temperature, fan=TclFan.HIGH
    )
    decoded = TclCommand.from_raw_timings(original.get_raw_timings())
    assert decoded is not None
    assert decoded.frame == original.frame


def test_off_timings_round_trip() -> None:
    """The off frame decodes as off."""
    original = TclCommand(power=False)
    decoded = TclCommand.from_raw_timings(original.get_raw_timings())
    assert decoded is not None
    assert decoded.power is False
    assert decoded.frame == OFF_FRAME


def test_invalid_timings_are_rejected() -> None:
    """A frame with a broken checksum or header returns None."""
    timings = TclCommand(power=True).get_raw_timings()
    assert TclCommand.from_raw_timings(timings[:-1]) is None
    assert TclCommand.from_raw_timings([]) is None
    assert TclCommand.from_raw_timings([3000, -1000, *timings[2:]]) is None


def _con_checksum(datos: bytes) -> bytes:
    """Completa los trece bytes con su checksum."""
    return datos + bytes([checksum(datos)])


def _timings(datos: bytes) -> list[int]:
    """Codifica catorce bytes arbitrarios como tiempos del protocolo."""
    tiempos = list(HEADER)
    for byte in datos:
        for bit in range(8):
            tiempos.append(BIT_MARK)
            tiempos.append(ONE_SPACE if byte >> bit & 1 else ZERO_SPACE)
    tiempos.append(TRAILER)
    return tiempos


def _frame_valido() -> bytearray:
    return bytearray(TclCommand(power=True).frame)


@pytest.mark.parametrize("temperature", [15, 31])
def test_build_frame_rejects_temperature_out_of_range(temperature: int) -> None:
    """Una temperatura fuera de 16..30 no produce frame."""
    with pytest.raises(ValueError):
        TclCommand(power=True, temperature=temperature)


def test_decode_rejects_a_wrong_mark() -> None:
    """Un pulso distinto de 500 us no es un bit del protocolo."""
    tiempos = TclCommand(power=True).get_raw_timings()
    tiempos[2] = 600
    assert TclCommand.from_raw_timings(tiempos) is None


def test_decode_rejects_an_unknown_space() -> None:
    """Un espacio que no es uno ni cero corta la decodificacion."""
    tiempos = TclCommand(power=True).get_raw_timings()
    tiempos[3] = -500
    assert TclCommand.from_raw_timings(tiempos) is None


def test_decode_rejects_a_wrong_trailer() -> None:
    """El ultimo pulso debe ser el trailer de 500 us."""
    tiempos = TclCommand(power=True).get_raw_timings()
    tiempos[-1] = 0
    assert TclCommand.from_raw_timings(tiempos) is None


def test_decode_rejects_a_bad_checksum() -> None:
    """Un byte alterado sin recalcular el checksum no se acepta."""
    datos = _frame_valido()
    datos[-1] ^= 0xFF
    assert TclCommand.from_raw_timings(_timings(bytes(datos))) is None


def test_decode_rejects_a_bad_header() -> None:
    """Los cinco primeros bytes son la cabecera fija del aparato."""
    datos = _frame_valido()
    datos[0] = 0x24
    assert TclCommand.from_raw_timings(_timings(_con_checksum(bytes(datos[:-1])))) is None


def test_decode_rejects_an_unknown_power_byte() -> None:
    """El byte de encendido solo admite el valor de on o el de off."""
    datos = _frame_valido()
    datos[5] = 0x30
    assert TclCommand.from_raw_timings(_timings(_con_checksum(bytes(datos[:-1])))) is None


def test_decode_rejects_an_unknown_mode() -> None:
    """Un modo fuera de la tabla no se decodifica."""
    datos = _frame_valido()
    datos[6] = 0x0F
    assert TclCommand.from_raw_timings(_timings(_con_checksum(bytes(datos[:-1])))) is None


def test_decode_rejects_a_temperature_out_of_range() -> None:
    """El byte de temperatura tambien se valida al decodificar."""
    datos = _frame_valido()
    datos[7] = 0x00
    assert TclCommand.from_raw_timings(_timings(_con_checksum(bytes(datos[:-1])))) is None
