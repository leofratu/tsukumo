"""Frases habladas que cada idioma debe definir."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Textos:
    bienvenida: str
    bienvenida_repregunta: str
    despedida: str
    ayuda: str
    no_entendido: str
    tiempo_agotado_chat: str
    tiempo_agotado_control: str
    error_ha: str
    en_segundo_plano: str
    ocupado_mismo_echo: str
    ocupado_otros_pedidos: str
    progresiva: str


@dataclass(frozen=True)
class TextosYoutube:
    no_query: str
    no_key: str
    no_result: str
    search_fail: str
    launch_fail: str
    abriendo: str
    abriendo_video: str
    sonido_listo: str
    sonido_fallo: str
    altavoz_desconocido: str
    conectar_listo: str
    conectar_fallo: str
    ayuda: str
