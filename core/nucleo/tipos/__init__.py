"""Los tipos de aparato de la herramienta `dispositivo`, en una lista a mano.

Un tipo nuevo agrega su línea de `import` y su línea en `TIPOS`, en orden
alfabético. No se descubren solos.
"""

from __future__ import annotations

from . import automatizacion
from . import boton
from . import clima
from . import cortina
from . import interruptor
from . import opcion
from . import parlante
from . import riego
from . import sensor
from . import tele

TIPOS = {
    tipo.nombre: tipo
    for tipo in (
        automatizacion.TIPO,
        boton.TIPO,
        clima.TIPO,
        cortina.TIPO,
        interruptor.TIPO,
        opcion.TIPO,
        parlante.TIPO,
        riego.TIPO,
        sensor.TIPO,
        tele.TIPO,
    )
}
