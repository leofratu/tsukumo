"""La forma de los textos de un idioma.

Cada campo es una frase o, donde hay gramática, una función que la arma. Ninguno
tiene valor por defecto: a un idioma incompleto le falla la construcción.
"""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass
from datetime import date
from typing import Any


@dataclass(frozen=True)
class Calendario:
    hora_formato: str
    hora_ambigua_rango: str
    hora_rango: str
    minutos_rango: str
    repeticion_desconocida: str
    faltan_dias: str
    dias_no_lista: str
    dias_fuera_de_rango: str
    dias_sin_repeticion: str
    fecha_formato: str
    fecha_no_existe: str
    fecha_muy_lejos: str
    fecha_pasada: str
    hora_local: str
    hora_pasada: str
    sin_hora_futura: str
    hoy: str
    manana: str
    fecha: Callable[[date], str]
    fecha_con_ano: Callable[[date], str]
    momento: Callable[[str, str], str]  # (día ya dicho, hora HH:MM)


@dataclass(frozen=True)
class Prompt:
    presentacion: str  # {nombre}
    presentacion_sin_casa: str  # {nombre}
    habla: str  # {variante}
    variante_habla: str  # en qué variante habla, si [live] no dice otra
    escucha: str  # {variante}
    variante_escucha: str  # en qué variante habla el usuario, si [live] no dice otra
    pedir_luz: str
    pedir_cambio: str
    automatizacion: str
    luz_pendiente: str
    busqueda: str
    nombre_dudoso: str  # {cosas}
    cosas_con_luces: str
    cosas_sin_luces: str
    despedidas: str  # {nombre}
    correccion: str
    llamado: str  # {activacion}, {otro_nombre}, {ejemplo}, {orden}
    otro_nombre: str  # {activacion}, {nombre}; solo si el asistente se llama distinto
    otro_asistente: str  # {activacion}
    ejemplo_luz: str
    ejemplo_sin_luz: str
    orden_casa: str
    orden_sin_casa: str
    herramientas_memoria: str
    lugar_sin_casa: str  # {lugar}


@dataclass(frozen=True)
class Lugar:
    inicial: str  # {lugar}
    conocido: str
    desconocido: str
    resto: str


@dataclass(frozen=True)
class Memoria:
    notas: str  # {notas}, una por línea
    lugar_casa: Lugar
    lugar_sin_casa: Lugar
    # Fragmentos de regex: lo que no se guarda. Se unen los de todos los idiomas.
    secretos: tuple[str, ...]
    no_entendi: str
    no_puedo_guardar: str
    no_guardo_secreto: str
    anotado: str
    no_pude_guardar: str
    guardado_sin_confirmar: str
    pide_mas: str
    no_pude_leer: str
    varias: str  # {notas}
    sin_coincidencias: str
    borrado: str  # {notas}
    no_pude_borrar: str
    borrado_parcial: Callable[[int], str]  # (cuántas se borraron)
    borrado_sin_confirmar: str


@dataclass(frozen=True)
class Encargos:
    instrucciones: str  # {ajeno}
    ajeno_sin_casa: str
    ajeno_con_luces: str
    ajeno_sin_luces: str
    limite_activos: Callable[[int], str]  # (máximo)
    limite_diario: Callable[[int], str]  # (máximo)
    reporte_desconocido: str
    reportante_desconocido: str
    dudoso_no_booleano: str
    resumen_no_texto: str
    resumen_largo: str  # {maximo}
    referencia_no_texto: str
    reporte_con_invalidos: str
    no_existe: str
    intento_anterior: str
    transicion: str  # {actual}, {nuevo}
    solo_en_curso: str
    pedido_no_texto: str
    pedido_con_invalidos: str
    pedido_largo: str  # {minimo}, {maximo}
    sin_id: str
    corrupto: str
    cancelado_antes: str
    cancelado_abierto: str
    vuelve_a_la_cola: str
    sin_reporte: str


@dataclass(frozen=True)
class Recordatorios:
    instrucciones: str
    # Por tipo del protocolo: cómo se nombra y el título por defecto.
    nombres: Mapping[str, str]
    titulos: Mapping[str, str]
    tipo_invalido: str
    dia_invalido: str
    dia_con_en_minutos: str
    ambigua_booleano: str
    en_minutos_mezclado: str
    en_minutos_rango: str  # {maximo}
    falta_hora: str
    dia_con_fecha: str
    dia_con_repeticion: str
    fecha_con_repeticion: str
    falta_entero: str
    texto_no_es_texto: str
    texto_caracteres: str
    texto_vacio: str
    texto_largo: str  # {maximo}
    limite_activos: Callable[[int], str]  # (máximo)
    sin_id: str
    no_existe: str
    falta_criterio: str
    varios: str
    no_encontrado: str
    disponible: str  # {tipo}, {texto}, {hora}
    nada_a_las: str  # {hora}
    nada_a_las_pero_hay: Callable[[str, list[str]], str]  # (hora, lo que sí hay)
    vencimiento_no_existe: str
    aviso_perdido_no_existe: str
    desactualizado: str
    cancelado: str
    vencimiento_y_hasta: str
    hasta_anterior: str
    hasta_lejos: str  # {maximo}
    posponer_rango: str  # {maximo}


@dataclass(frozen=True)
class Avisos:
    recordatorio: str  # {tipo}, {texto}, {hora}
    atrasado: str  # {tipo}, {texto}, {hora}
    perdido: str  # {texto}
    perdidos: str  # {cuantos}, {texto}
    encargo_pregunta: str  # {nombre}, {resumen}
    encargo_espera: str  # {nombre}
    encargo_listo: str  # {nombre}
    encargo_dudoso: str  # {nombre}
    encargo_fallido: str  # {nombre}


@dataclass(frozen=True)
class Fallos:
    """Lo que se dice cuando una herramienta no alcanza a empezar, a terminar o a guardar."""

    no_empezo: str
    no_termino: str
    sin_disco: str


@dataclass(frozen=True)
class Herramientas:
    no_tengo: str
    fallos: Mapping[str, Fallos]  # por nombre de herramienta
    no_entendi: str
    luz_no_permitida: str
    dispositivo_fuera_de_lista: str
    dispositivo_ocupado: str
    quedo_para: str  # {cuando}
    ya_estaba_puesto: str  # {cuando}
    sin_recordatorios: str
    recordatorios_activos: str  # {lista}
    mas_sin_listar: str  # {cuantos}
    cancelado_agotado: Mapping[str, str]  # por tipo, {texto}
    quedan_activas: str  # {lista}
    y_mas: str  # {cuantos}
    cancele_recordatorio: Mapping[str, str]  # por tipo, {texto}, {cuando}
    varios_calzan: str  # {lista}
    tipo_invalido: str
    texto_largo: str  # {maximo}
    limite_recordatorios: Callable[[int], str]  # (máximo)
    quedo_anotado: str  # {id}
    cancele_encargo: str  # {id}
    chat_abierto: str
    encargo_no_encontrado: str
    limite_diario: Callable[[int], str]  # (máximo)
    limite_encargos: Callable[[int], str]  # (máximo)
    pedido_largo: str  # {minimo}, {maximo}
    no_cancelable: str
    cambio_no_anotado: str
    encargos_ilegibles: str
    estados: Mapping[str, str]  # por estado del encargo
    repetido: Mapping[str, str]  # por situación del encargo, {id}
    sin_extracto: str
    resumen: str  # {resumen}
    sin_noticias: str  # {desde}
    sin_encargos: str
    encargos_activos: str  # {lista}
    encargo_terminado: str  # {lista}, con uno solo
    encargos_terminados: str  # {lista}
    sin_puente: str


@dataclass(frozen=True)
class Textos:
    calendario: Calendario
    # La dataclass la declara `nucleo/catalogo.py`.
    catalogo: Any
    prompt: Prompt
    memoria: Memoria
    encargos: Encargos
    recordatorios: Recordatorios
    herramientas: Herramientas
    avisos: Avisos
    # Por nombre de tipo de aparato y de proveedor de voz; la dataclass de cada
    # uno la declara su propio módulo.
    tipos: Mapping[str, Any]
    voz: Mapping[str, Any]
