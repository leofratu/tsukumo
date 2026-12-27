# Guarda

`scripts/guarda.sh` (`scripts/check.sh guarda`) busca datos personales y claves en lo versionado y en lo nuevo que git no ignora, tal como está en el árbol de trabajo: no mira el índice, el historial ni los mensajes de commit.

La lista propia (`JARVIS_GUARDA_PRIVADA`) es texto literal, un término por línea, sin distinguir mayúsculas; `#` comenta y la barra invertida es un error. Un término calza en cualquier parte, también dentro de otra palabra; `=término` calza solo como palabra completa, sin una letra, dígito o `_` pegado a ningún lado.

Cada hallazgo `privado` del contenido se informa con la huella de su línea (12 caracteres del sha256 de la línea sin espacios en los bordes), igual que los de gitleaks. Una excepción `privado | ruta | huella | motivo` cubre solo esa línea: si cambia, vuelve a detectarse. Con `*` cubre el archivo entero, y es lo único que sirve para un nombre de archivo.

Un archivo con marca UTF-16 o UTF-32 se revisa dos veces: decodificado y como bytes.

Los binarios se revisan como bytes: lo comprimido o en UTF-16 sin BOM que lleven dentro no se ve, y la guarda dice cuántos son.
