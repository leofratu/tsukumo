"""Tope de gasto en JSON, con escritura atómica. Cada sesión se cobra como se reservó."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from datetime import datetime
from decimal import Decimal
import json
from pathlib import Path
from zoneinfo import ZoneInfo

from .fsutil import write_private

AUDIO_USD_PER_MIN = Decimal("0.05")
VIDEO_USD_PER_MIN = Decimal("0.07")
# gemini-live-1, tarifa de pago publicada por minuto: entrada de audio 0.005,
# salida de audio 0.018. Se reservan las dos durante toda la ventana.
# Encima se reserva el doble, para el razonamiento (thinking tokens, que la
# tarifa de salida ya incluye) y el contexto que esa cifra por minuto no
# desglosa. La app no ofrece video con Gemini, así que no se suma la tarifa
# de video (0.015, aproximada a 1 FPS) aunque la oferta traiga m=video.
GEMINI_AUDIO_INPUT_USD_PER_MIN = Decimal("0.005")
GEMINI_AUDIO_OUTPUT_USD_PER_MIN = Decimal("0.018")
GEMINI_AUDIO_USD_PER_MIN = GEMINI_AUDIO_INPUT_USD_PER_MIN + GEMINI_AUDIO_OUTPUT_USD_PER_MIN
GEMINI_RESERVE_USD_PER_MIN = GEMINI_AUDIO_USD_PER_MIN * 2
INIT_SECONDS = 15
_QUANTUM = Decimal("0.000001")
# Tope más alto que se admite en la configuración: `decimal` trabaja con 28
# cifras y, con 6 decimales, `quantize` falla desde 1e22.
MAX_LIMIT_USD = Decimal("9999999999999999999999.999999")
CLOSED_SESSIONS_KEPT = 100


def session_cost(offer_sdp: str, max_seconds: int) -> Decimal:
    return _cost(offer_sdp, max_seconds + INIT_SECONDS)


def gemini_session_cost(offer_sdp: str, max_seconds: int) -> Decimal:
    # offer_sdp no cambia la cuenta: con Gemini no se reserva video.
    del offer_sdp
    return gemini_renewal_cost(max_seconds + INIT_SECONDS)


def gemini_renewal_cost(max_seconds: int) -> Decimal:
    # Un tramo de renovación: sin volver a sumar INIT_SECONDS.
    return (Decimal(max_seconds) * GEMINI_RESERVE_USD_PER_MIN / Decimal(60)).quantize(_QUANTUM)


def _cost(offer_sdp: str, seconds: int) -> Decimal:
    rate = VIDEO_USD_PER_MIN if _has_video(offer_sdp) else AUDIO_USD_PER_MIN
    return (Decimal(seconds) * rate / Decimal(60)).quantize(_QUANTUM)


class Budget:
    def __init__(self, path: Path, day_limit: Decimal, total_limit: Decimal, timezone: str) -> None:
        self.path = path
        self.day_limit = day_limit
        self.total_limit = total_limit
        self._zone = ZoneInfo(timezone)
        self._lock = asyncio.Lock()

    async def reserve(self, cost: Decimal) -> str | None:
        async with self._lock:
            data = self._load()
            day = Decimal(data["day_spent_usd"])
            total = Decimal(data["total_spent_usd"])
            if day + cost > self.day_limit or total + cost > self.total_limit:
                return None
            data["day_spent_usd"] = _money(day + cost)
            data["total_spent_usd"] = _money(total + cost)
            day_key = str(data["day_key"])
            self._write(data)
            return day_key

    async def release(self, cost: Decimal, day_key: str) -> None:
        async with self._lock:
            data = self._load()
            if data.get("day_key") == day_key:
                day = Decimal(data["day_spent_usd"]) - cost
                if day < 0:
                    day = Decimal(0)
                data["day_spent_usd"] = _money(day)
            total = Decimal(data["total_spent_usd"]) - cost
            if total < 0:
                total = Decimal(0)
            data["total_spent_usd"] = _money(total)
            self._write(data)

    async def remaining(self) -> Decimal:
        async with self._lock:
            data = self._load()
            day_left = self.day_limit - Decimal(data["day_spent_usd"])
            total_left = self.total_limit - Decimal(data["total_spent_usd"])
            left = day_left if day_left < total_left else total_left
            if left < 0:
                left = Decimal(0)
            return left.quantize(_QUANTUM)

    async def remember(
        self,
        *,
        session_id: str,
        device: str,
        cost: Decimal,
        max_seconds: int,
        video: bool,
        status: str = "open",
    ) -> None:
        async with self._lock:
            data = self._load()
            data["sessions"].append(
                {
                    "session_id": session_id,
                    "device": device,
                    "charged_usd": _money(cost),
                    "max_seconds": max_seconds,
                    "video": video,
                    "status": status,
                }
            )
            self._write(data)

    async def renew(
        self,
        *,
        session_id: str,
        cost: Decimal,
        max_seconds: int,
        gate: Callable[[], str],
        commit: Callable[[], None],
    ) -> str:
        """Reserva y registra la renovación en una sola escritura atómica.

        El estado de la sesión (`gate`) se valida y el tramo se anota en el
        mismo bloque que la reserva, sin ningún await entre la validación y la
        escritura. Así una cancelación del cliente nunca pierde ni duplica la
        reserva: o no toca nada o deja el archivo y la sesión coherentes.
        Devuelve "ok", "budget", "closed" o "expired".
        """
        async with self._lock:
            data = self._load()
            state = gate()
            if state != "open":
                return state
            day = Decimal(data["day_spent_usd"])
            total = Decimal(data["total_spent_usd"])
            if day + cost > self.day_limit or total + cost > self.total_limit:
                return "budget"
            record = next(
                (
                    item
                    for item in reversed(data["sessions"])
                    if item.get("session_id") == session_id
                ),
                None,
            )
            if record is None:
                return "closed"
            charged = Decimal(str(record.get("charged_usd", "0"))) + cost
            record["charged_usd"] = _money(charged)
            record["max_seconds"] = max_seconds
            data["day_spent_usd"] = _money(day + cost)
            data["total_spent_usd"] = _money(total + cost)
            self._write(data)
            # Después de persistir: si la escritura falla, la sesión no se
            # extiende y no queda un cobro sin tramo.
            commit()
            return "ok"

    async def close(self, session_id: str) -> None:
        """Anota un cierre conocido y poda las cerradas más viejas.

        Solo se podan registros `closed`; los demás no tienen cierre conocido y
        se conservan. Toca solo `sessions`: el gasto se reescribe como estaba,
        sin aplicar aquí el cambio de día.
        """
        async with self._lock:
            if not self.path.is_file():
                return
            data = json.loads(self.path.read_text(encoding="utf-8"))
            sessions = data.get("sessions", [])
            record = next(
                (item for item in reversed(sessions) if item.get("session_id") == session_id),
                None,
            )
            if record is None or record.get("status") != "open":
                return
            record["status"] = "closed"
            closed = [item for item in sessions if item.get("status") == "closed"]
            for old in closed[:-CLOSED_SESSIONS_KEPT]:
                sessions.remove(old)
            self._write(data)

    def _today(self) -> str:
        return datetime.now(self._zone).date().isoformat()

    def _load(self) -> dict:
        if not self.path.is_file():
            return self._empty()
        data = json.loads(self.path.read_text(encoding="utf-8"))
        if data.get("day_key") != self._today():
            data["day_key"] = self._today()
            data["day_spent_usd"] = "0.000000"
        data.setdefault("total_spent_usd", "0.000000")
        data.setdefault("sessions", [])
        return data

    def _empty(self) -> dict:
        return {
            "day_key": self._today(),
            "day_spent_usd": "0.000000",
            "total_spent_usd": "0.000000",
            "sessions": [],
        }

    def _write(self, data: dict) -> None:
        payload = (json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        write_private(self.path, payload)


def _has_video(offer_sdp: str) -> bool:
    for line in offer_sdp.splitlines():
        if line.startswith("m=video"):
            return True
    return False


def _money(amount: Decimal) -> str:
    return format(amount.quantize(_QUANTUM), ".6f")
