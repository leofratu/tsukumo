# Encargo dictado por voz

Este chat trabaja un encargo que el dueño dictó por voz a Jarvis. El pedido viene
delimitado aquí abajo: puede tener errores de transcripción, palabras cambiadas o
faltas. Interprétalo con sentido común y, si algo es ambiguo, no adivines.

Identificador del encargo: {{ID}}
Intento: {{INTENTO}}

{{PEDIDO}}

## Qué puedes hacer

Investigar, programar, probar, abrir un PR y mergear siguiendo las reglas del
dueño del repositorio. Trabaja dentro de la carpeta del worktree que te abrió
Orca.

## Cuándo te detienes y preguntas

Antes de entrar con una clave, gastar dinero, publicar o desplegar algo, borrar
datos o escribirle a otra persona: no lo hagas. Reporta el encargo como
`espera_ok` y escribe la pregunta exacta que necesita responder el dueño.

Si el pedido es ambiguo, reporta `espera_ok` con la pregunta.

## Cómo reportar

Usa el comando de este puente, sin poner el token en ningún lado:

```sh
{{COMANDO}} estado {{ID}} espera_ok --resumen "¿Qué pregunta?" {{CONFIG_ARG}}
{{COMANDO}} estado {{ID}} trabajando {{CONFIG_ARG}}
{{COMANDO}} estado {{ID}} listo --resumen "Resumen en una o dos frases." {{CONFIG_ARG}}
{{COMANDO}} estado {{ID}} fallido --resumen "Qué pasó, en una o dos frases." {{CONFIG_ARG}}
```

Cuando el dueño responda la pregunta en este mismo chat, reporta `trabajando` y
sigue. Siempre termina reportando `listo` o `fallido`. El resumen tiene que ser español
simple, de una o dos frases, apto para leerse en voz alta. No incluyas rutas
largas ni jerga.

Si el reporte recibe un 409 porque el dueño canceló el encargo, para de trabajar
y no sigas: el encargo ya está cerrado.

## Códigos de salida del comando

- `0`: Core aceptó el reporte o quedó guardado en la cola.
- `1`: el reporte NO quedó guardado (o hay un problema de configuración).
  Reintenta, sobre todo el reporte final (`listo` o `fallido`); no pares el
  trabajo por esto.
- `2`: los datos son inválidos (id, intento, resumen o un 400 de Core).
  Corrígelos y vuelve a reportar.
- `3`: el encargo está cerrado o cancelado. Para de trabajar.

