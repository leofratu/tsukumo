# Idiomas

Lo que Jarvis dice, o le da al modelo para que lo diga. Se elige al arrancar con
`[live] idioma`; ausente es `es`.

Los nombres de herramientas, los valores de enumeración (`diaria`, `mañana`,
`lunes`…), las claves del TOML y los campos JSON son protocolo: van en español en
todos los idiomas y se quedan en el código. Los registros y los mensajes de
consola para quien opera Core tampoco van aquí.

## Mudar un archivo

1. Fija con una prueba las frases actuales, byte a byte.
2. En `contrato.py`, agrega una dataclass congelada del área, sin valores por
   defecto, y su campo en `Textos`. Escribe `es/<area>.py` y súmalo a
   `es/__init__.py`.
3. Qué forma darle a cada cosa:
   - frase: `str`, con huecos `{nombre}`;
   - gramática (fecha, género, lista): una función pequeña;
   - lo que se dice según un valor: un mapa de protocolo o configuración a texto
     (`{"living": "del living"}`); las claves no se traducen;
   - lo que interpreta lo oído también depende del idioma: regex como
     `re.Pattern`, con grupos con nombre, y sinónimos como mapa de valor de
     protocolo a `frozenset` de palabras (`{"cool": frozenset({"frio"})}`); una
     raíz o palabra que el código compara (`startswith("apag")`), como `str`.
4. En el código, pide la frase al usarla: `textos().<area>.<campo>`. Nunca en una
   constante de módulo ni en un valor por defecto de un parámetro.
5. Crea `tests/test_idioma_<area>.py` (uno por área) con el fixture `juguete` y
   `campos_dichos` de `tests/juguete_idioma.py`: recorre cada salida y declara en
   `datos` lo que pone la prueba, como el nombre de una habitación. Un patrón de
   juguete solo calza con su marca, `⟦<area>.<campo>⟧`: pásala como lo oído. Lo
   que interpreta no sale dicho: réstalo de los campos que esperas ver.
6. Revisa a mano las palabras sueltas y las regex del archivo, que la guarda de
   `tests/test_idioma_literales.py` no detecta.

## Tipos de aparato y proveedores de voz

El tipo o proveedor declara su dataclass `Frases` en su propio módulo y la pide
con una función corta:

```python
def frases() -> Frases:
    return textos().tipos["cortina"]  # o .voz["<proveedor>"]
```

Sus textos van en `es/tipos/<tipo>.py` o `es/voz/<proveedor>.py`, que importan
`Frases`, y se suman al mapa `tipos` o `voz` de `es/__init__.py`.

## Sumar un idioma

1. Copia `es/` a `<xx>/` y traduce los textos.
2. En `__init__.py`, agrega cómo cargarlo y su línea en `IDIOMAS`. El paquete
   del idioma se importa dentro de esa función, nunca arriba del archivo.
3. Con Gemini, pon `gemini.language` en `<xx>` o `<xx>-…`.
