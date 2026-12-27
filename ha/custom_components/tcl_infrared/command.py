"""TCL air conditioner infrared frame.

The unit only understands a single 14-byte frame. The codes were read from the
remote control of a TCL air conditioner owned by the author and tested on that
unit; they are not the 112-bit layout used by ``tcl112`` commands.
"""

from __future__ import annotations

from enum import IntEnum

from infrared_protocols.commands import Command

FRAME_LENGTH = 14

MODULATION = 38000
REPEAT_COUNT = 0

HEADER = (3000, -1650)
BIT_MARK = 500
ONE_SPACE = -1050
ZERO_SPACE = -325
TRAILER = 500

POWER_ON = 0x24
POWER_OFF = 0x20

MIN_TEMP = 16
MAX_TEMP = 30
DEFAULT_TEMP = 24

OFF_FRAME = bytes.fromhex("23cb26010020030f0000000088cf")


class TclMode(IntEnum):
    """Operating modes carried by byte 6."""

    HEAT = 0x1
    DRY = 0x2
    COOL = 0x3
    FAN_ONLY = 0x7
    AUTO = 0x8


class TclFan(IntEnum):
    """Fan speeds carried by byte 8."""

    AUTO = 0x0
    LOW = 0x2
    MEDIUM = 0x3
    HIGH = 0x5


def checksum(data: bytes) -> int:
    """Return the additive checksum of the first 13 bytes."""
    return sum(data) & 0xFF


def build_frame(
    *,
    power: bool,
    mode: TclMode,
    temperature: int,
    fan: TclFan,
) -> bytes:
    """Build the 14-byte frame for a state.

    An off frame is always the same bytes, whatever mode or temperature is
    requested: the unit ignores those fields when the power bit is off.
    """
    if not power:
        return OFF_FRAME

    if not MIN_TEMP <= temperature <= MAX_TEMP:
        raise ValueError("temperature must be between 16 and 30")

    data = bytes(
        [
            0x23,
            0xCB,
            0x26,
            0x01,
            0x00,
            POWER_ON,
            int(TclMode(mode)),
            31 - temperature,
            int(TclFan(fan)),
            0x00,
            0x00,
            0x00,
            0x88,
        ]
    )
    return data + bytes([checksum(data)])


class TclCommand(Command):
    """A single TCL air conditioner frame, sent once per order."""

    def __init__(
        self,
        *,
        power: bool = True,
        mode: TclMode = TclMode.COOL,
        temperature: int = DEFAULT_TEMP,
        fan: TclFan = TclFan.AUTO,
    ) -> None:
        super().__init__(modulation=MODULATION, repeat_count=REPEAT_COUNT)
        self.power = power
        self.mode = TclMode(mode)
        self.temperature = temperature
        self.fan = TclFan(fan)
        self.data = build_frame(
            power=power, mode=self.mode, temperature=temperature, fan=self.fan
        )

    @property
    def frame(self) -> bytes:
        """Return the 14 bytes put on the wire."""
        return self.data

    def get_raw_timings(self) -> list[int]:
        """Encode the frame as pulse/space timings in microseconds.

        3000 and -1650 for the header, then one mark and one space per bit, least
        significant bit first, and a final 500 mark. The emitter appends the
        trailing pause, so the last entry here is positive.
        """
        timings = list(HEADER)
        for byte in self.data:
            for bit in range(8):
                timings.append(BIT_MARK)
                timings.append(ONE_SPACE if byte >> bit & 1 else ZERO_SPACE)
        timings.append(TRAILER)
        return timings

    @classmethod
    def from_raw_timings(cls, timings: list[int]) -> TclCommand | None:
        """Decode a frame, returning None when the timings are not this protocol."""
        position = 0

        def take() -> int:
            nonlocal position
            if position >= len(timings):
                raise ValueError("truncated TCL frame")
            value = timings[position]
            position += 1
            return value

        try:
            if (take(), take()) != HEADER:
                return None

            data = bytearray()
            for _ in range(FRAME_LENGTH):
                value = 0
                for bit in range(8):
                    if take() != BIT_MARK:
                        return None
                    space = take()
                    if space == ONE_SPACE:
                        value |= 1 << bit
                    elif space != ZERO_SPACE:
                        return None
                data.append(value)

            if take() != TRAILER:
                return None
        except ValueError:
            return None

        if checksum(bytes(data[:-1])) != data[-1]:
            return None
        if data[:5] != b"\x23\xcb\x26\x01\x00":
            return None

        power = data[5] == POWER_ON
        if not power and data[5] != POWER_OFF:
            return None
        try:
            mode = TclMode(data[6] & 0x0F)
            fan = TclFan(data[8] & 0x0F)
        except ValueError:
            return None
        temperature = 31 - (data[7] & 0x0F)
        if not MIN_TEMP <= temperature <= MAX_TEMP:
            return None

        return cls(power=power, mode=mode, temperature=temperature, fan=fan)
