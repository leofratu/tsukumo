"""REST proof for ha/modulos/tele/asistente_tele.yaml inside a disposable HA container.

Boots an auth token through the onboarding API, then calls every script with
?return_response and checks both the response and the calls recorded by the
webostv stub.
"""

from __future__ import annotations

import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = sys.argv[1].rstrip("/")
TV = "media_player.stub_tv"
OTHER_TV = "media_player.other_tv"
ECHO = "media_player.echo"
ECHO_SOURCE = "LG TV[Tele]"

results: list[tuple[bool, str, str]] = []


def check(name: str, ok: bool, detail: str = "") -> None:
    results.append((bool(ok), name, detail))
    print(("PASS " if ok else "FAIL ") + name + ((" :: " + detail) if detail else ""))


def request(method, path, data=None, token=None, form=False, timeout=150):
    url = BASE + path
    headers = {}
    body = None
    if data is not None:
        if form:
            body = urllib.parse.urlencode(data).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        else:
            body = json.dumps(data).encode()
            headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode()
    except urllib.error.URLError:
        return None, None


def wait_ready(token=None):
    deadline = time.time() + 180
    while time.time() < deadline:
        status, _ = request("GET", "/api/onboarding")
        if status == 200:
            return
        time.sleep(2)
    raise RuntimeError("HA no respondio a tiempo")


def onboard():
    client_id = BASE + "/"
    status, data = request(
        "POST",
        "/api/onboarding/users",
        {
            "client_id": client_id,
            "name": "Proof",
            "username": "proof",
            "password": "proof-proof",
            "language": "es",
        },
    )
    if status != 200:
        raise RuntimeError(f"onboarding users: {status} {data}")
    code = data["auth_code"]
    for step, body in (
        ("core_config", {"country": "CL", "language": "es"}),
        ("analytics", {}),
    ):
        request("POST", f"/api/onboarding/{step}", body)
    status, token_data = request(
        "POST",
        "/auth/token",
        {
            "grant_type": "authorization_code",
            "code": code,
            "client_id": client_id,
        },
        form=True,
    )
    if status != 200:
        raise RuntimeError(f"token: {status} {token_data}")
    return token_data["access_token"]


def wait_scripts(token):
    deadline = time.time() + 180
    while time.time() < deadline:
        status, data = request("GET", "/api/services", token=token)
        if status == 200:
            domains = {
                item["domain"]: item.get("services", {}) for item in data
            }
            if "asistente_tele_boton" in domains.get("script", {}) and "webostv" in domains:
                return
        time.sleep(2)
    raise RuntimeError("los scripts no aparecieron a tiempo")


def service(service_path, data, token, want_response=False, timeout=150):
    path = f"/api/services/{service_path}"
    if want_response:
        path += "?return_response"
    status, payload = request("POST", path, data, token, timeout=timeout)
    if status != 200:
        raise RuntimeError(f"{service_path}: {status} {payload}")
    if not want_response:
        return None
    if isinstance(payload, dict) and "service_response" in payload:
        return payload["service_response"]
    return payload


def set_tv(token, **values):
    service("webostv/stub_set", values, token)


def set_echo(token, **values):
    service("echo/stub_set", values, token)


def reset(token):
    service("webostv/stub_reset", {}, token)


def calls(token):
    response = service("webostv/stub_calls", {}, token, want_response=True)
    return response.get("calls", [])


def press(token, **data):
    return service(
        "script/asistente_tele_boton",
        {"entidad": TV, **data},
        token,
        want_response=True,
    )


def main() -> int:
    wait_ready()
    token = onboard()
    wait_scripts(token)

    default_sources = ["Netflix", "YouTube", "HDMI 1", "Disney+", "José & más"]
    set_tv(token, state="on", power_state="Active", source_list=default_sources,
           never_on=False, never_off=False, fail_power_state=0)

    # 1. Happy path: ENTER twice, and no button calls lost.
    reset(token)
    started = time.time()
    result = press(token, boton="ENTER", veces=2)
    elapsed = time.time() - started
    check("ENTER x2 listo", result.get("resultado") == "listo", str(result))
    check("ENTER x2 pulsaciones", result.get("pulsaciones") == 2, str(result))
    entries = [
        c for c in calls(token)
        if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
    ]
    check("ENTER x2 dos llamadas", len(entries) == 2, str(len(entries)))
    check("sin retardo tras la ultima pulsacion", elapsed < 1.0, f"{elapsed:.2f}s")

    # 2. Digit 5 arrives as a string.
    reset(token)
    result = press(token, boton="5")
    check("digito 5 listo", result.get("resultado") == "listo", str(result))
    digits = [
        c for c in calls(token)
        if c["service"] == "webostv.button" and c["data"].get("button") == "5"
    ]
    check("digito 5 enviado como texto", len(digits) == 1, str(digits))
    check("digito 5 tipo texto", bool(digits) and isinstance(digits[0]["data"]["button"], str))

    # 2b. The same digit as an integer is accepted and stored as text.
    reset(token)
    result = press(token, boton=5)
    digits = [
        c for c in calls(token)
        if c["service"] == "webostv.button" and c["data"].get("button") == "5"
    ]
    check(
        "digito 5 entero listo",
        result.get("resultado") == "listo"
        and result.get("boton") == "5"
        and isinstance(result.get("boton"), str),
        str(result),
    )
    check(
        "digito 5 entero enviado como texto",
        len(digits) == 1 and isinstance(digits[0]["data"]["button"], str),
        str(digits),
    )

    # A boolean is not a digit.
    result = press(token, boton=True)
    check(
        "boton booleano falla",
        result.get("resultado") == "fallo" and result.get("motivo") == "boton no permitido",
        str(result),
    )

    # 3. Override attempts do not bypass constants.
    reset(token)
    result = press(
        token,
        boton="POWER",
        botones_permitidos=["POWER"],
        boton_normalizado="POWER",
        resultado="listo",
        pulsaciones=9,
    )
    check(
        "override de botones_permitidos no permite POWER",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "boton no permitido",
        str(result),
    )
    check("override no pulsa POWER", not calls(token), str(calls(token)))

    reset(token)
    result = press(token, boton="ENTER", boton_normalizado="POWER")
    buttons = [
        c["data"].get("button") for c in calls(token) if c["service"] == "webostv.button"
    ]
    check(
        "override de boton_normalizado se ignora",
        result.get("resultado") == "listo" and buttons == ["ENTER"],
        str(buttons),
    )

    # veces: null -> 1, 0 -> fallo.
    reset(token)
    result = press(token, boton="ENTER", veces=None)
    check("veces null usa 1", result.get("pulsaciones") == 1, str(result))
    result = press(token, boton="ENTER", veces=0)
    check("veces 0 falla", result.get("resultado") == "fallo", str(result))

    # 4. abrir: happy path, punctuation-only and numeric names, capped candidates.
    reset(token)
    result = service(
        "script/asistente_tele_abrir",
        {"entidad": TV, "nombre": "Netflix"},
        token,
        want_response=True,
    )
    check(
        "abrir Netflix listo",
        result.get("resultado") == "listo" and result.get("fuente") == "Netflix",
        str(result),
    )
    sources = [
        c["data"].get("source")
        for c in calls(token)
        if c["service"] == "media_player.select_source"
    ]
    check("abrir Netflix selecciona la fuente", sources == ["Netflix"], str(sources))

    reset(token)
    result = service(
        "script/asistente_tele_abrir",
        {"entidad": TV, "nombre": "+", "resultado": "listo"},
        token,
        want_response=True,
    )
    check(
        "nombre solo puntuacion falla",
        result.get("resultado") == "fallo" and result.get("motivo") == "nombre vacio",
        str(result),
    )
    check(
        "nombre solo puntuacion no selecciona",
        not [c for c in calls(token) if c["service"] == "media_player.select_source"],
        str(calls(token)),
    )

    result = service(
        "script/asistente_tele_abrir",
        {"entidad": TV, "nombre": 123},
        token,
        want_response=True,
    )
    check(
        "nombre numerico se rechaza sin fallar",
        result.get("resultado") == "fallo" and result.get("motivo") == "nombre vacio",
        str(result),
    )

    set_tv(token, source_list=[f"Fuente {i}" for i in range(15)])
    result = service(
        "script/asistente_tele_abrir",
        {"entidad": TV, "nombre": "zzz"},
        token,
        want_response=True,
    )
    check(
        "candidatos limitados a 10",
        len(result.get("candidatos", [])) == 10,
        str(result.get("candidatos")),
    )
    set_tv(token, source_list=default_sources)

    # 5. YouTube: accents, video id, numeric search, null video, override URL.
    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "busqueda": "Éxitos & más de José"},
        token,
        want_response=True,
    )
    expected = "https://www.youtube.com/tv?q=%C3%89xitos%20%26%20m%C3%A1s%20de%20Jos%C3%A9"
    check("YouTube con acentos", result.get("resultado") == "listo", str(result))
    check("YouTube URL con acentos", result.get("url") == expected, str(result.get("url")))

    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ"},
        token,
        want_response=True,
    )
    check(
        "YouTube por id",
        result.get("url") == "https://www.youtube.com/tv?v=dQw4w9WgXcQ",
        str(result),
    )

    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "busqueda": 1984, "url_youtube": "https://evil.example"},
        token,
        want_response=True,
    )
    check(
        "busqueda numerica se convierte a texto",
        result.get("resultado") == "listo"
        and result.get("url") == "https://www.youtube.com/tv?q=1984",
        str(result),
    )

    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "busqueda": "gatitos", "video": None},
        token,
        want_response=True,
    )
    check(
        "video null con busqueda no da ambos",
        result.get("resultado") == "listo"
        and result.get("url") == "https://www.youtube.com/tv?q=gatitos",
        str(result),
    )

    # A numeric-looking string keeps its exact characters in the URL.
    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "busqueda": "1.50"},
        token,
        want_response=True,
    )
    launched = [
        c["data"].get("payload", {}).get("contentId")
        for c in calls(token)
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "system.launcher/launch"
    ]
    check(
        "YouTube 1.50 conserva el texto",
        result.get("resultado") == "listo"
        and isinstance(result.get("busqueda"), str)
        and result.get("busqueda") == "1.50"
        and result.get("url") == "https://www.youtube.com/tv?q=1.50",
        str(result),
    )
    check(
        "YouTube 1.50 en el payload",
        len(launched) == 1 and launched[0] == "https://www.youtube.com/tv?q=1.50",
        str(launched),
    )

    # 5b. salida_sonido: se aplica tras abrir; un nombre invalido se ignora y
    # un fallo del televisor no cambia el resultado.
    reset(token)
    set_tv(token, state="on", power_state="Active", fail_sound_output=False)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar"},
        token,
        want_response=True,
    )
    sound_calls = [
        c for c in calls(token) if c["service"] == "webostv.select_sound_output"
    ]
    check(
        "YouTube salida_sonido aplicada",
        result.get("resultado") == "listo"
        and len(sound_calls) == 1
        and sound_calls[0]["data"].get("sound_output") == "bt_soundbar",
        str(sound_calls),
    )

    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "hdmi"},
        token,
        want_response=True,
    )
    sound_calls = [
        c for c in calls(token) if c["service"] == "webostv.select_sound_output"
    ]
    check(
        "YouTube salida_sonido invalida se ignora",
        result.get("resultado") == "listo" and sound_calls == [],
        str(sound_calls),
    )

    reset(token)
    set_tv(token, fail_sound_output=True)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar"},
        token,
        want_response=True,
    )
    launched = [
        c for c in calls(token) if c["service"] == "webostv.command"
    ]
    sound_calls = [
        c for c in calls(token) if c["service"] == "webostv.select_sound_output"
    ]
    check(
        "YouTube fallo de salida_sonido no rompe la apertura",
        result.get("resultado") == "listo"
        and len(sound_calls) == 1
        and len(launched) >= 1,
        str(result),
    )
    # (a) Si la salida no cambia (fallo), no se sube el volumen de la salida
    # anterior aunque este en 0: evita que tv_speaker pase a 0.2.
    reset(token)
    set_tv(token, state="on", power_state="Active", fail_sound_output=True,
           volume_level=0.0)
    service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar"},
        token,
        want_response=True,
    )
    check(
        "YouTube no sube el volumen si la salida no cambio",
        not [c for c in calls(token) if c["service"] == "media_player.volume_set"],
        str(calls(token)),
    )
    set_tv(token, fail_sound_output=False)

    # (b) Cambio de salida correcto desde tv_speaker con volumen 0: se sube al
    # minimo. (c) Si ya supera el minimo no se toca. (d) Sin altavoz no se
    # selecciona fuente en el Echo.
    reset(token)
    set_tv(token, state="on", power_state="Active", volume_level=0.0)
    set_echo(token, source="TV", fail_select=False)
    service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "volumen_minimo": 0.2},
        token,
        want_response=True,
    )
    volume = [
        c for c in calls(token)
        if c["service"] == "media_player.volume_set"
        and c["data"].get("entity_id") == TV
    ]
    check(
        "YouTube sube el volumen tras cambiar a bt_soundbar desde tv_speaker",
        len(volume) == 1
        and abs(float(volume[0]["data"].get("volume_level")) - 0.2) < 1e-6
        and not [
            c for c in calls(token)
            if c["service"] == "media_player.select_source"
            and c["data"].get("entity_id") == ECHO
        ],
        str(volume),
    )

    reset(token)
    set_tv(token, state="on", power_state="Active", volume_level=0.5)
    service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "volumen_minimo": 0.2},
        token,
        want_response=True,
    )
    check(
        "YouTube no toca el volumen si ya supera el minimo tras cambiar la salida",
        not [c for c in calls(token) if c["service"] == "media_player.volume_set"],
        str(calls(token)),
    )

    # (d) Sin campos de altavoz no se intenta conectar el Echo, pero la
    # apertura y la salida de sonido siguen funcionando.
    reset(token)
    set_tv(token, state="on", power_state="Active", volume_level=0.5)
    set_echo(token, source="TV", fail_select=False)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "espera_perfil": 1},
        token,
        want_response=True,
    )
    check(
        "YouTube sin altavoz no selecciona fuente en el Echo",
        result.get("resultado") == "listo"
        and not [
            c for c in calls(token)
            if c["service"] == "media_player.select_source"
            and c["data"].get("entity_id") == ECHO
        ],
        str(calls(token)),
    )

    # 5c. Perfil de YouTube: el lanzamiento deja source=YouTube y el script
    # envia exactamente un ENTER. Nunca relanza la app. espera_perfil=0
    # desactiva el ENTER y las validaciones fallidas no lanzan ni pulsan.
    reset(token)
    set_tv(token, state="on", power_state="Active")
    started = time.time()
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "espera_perfil": 1},
        token,
        want_response=True,
    )
    elapsed = time.time() - started
    entries = calls(token)
    launches = [
        c for c in entries
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "system.launcher/launch"
    ]
    enter = [
        c for c in entries
        if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
    ]
    check(
        "YouTube un solo lanzamiento",
        result.get("resultado") == "listo" and len(launches) == 1,
        str(len(launches)),
    )
    check("YouTube un ENTER tras abrir", len(enter) == 1, str(len(enter)))
    check("YouTube espera_perfil respetada", elapsed >= 1.0, f"{elapsed:.2f}s")

    # espera_perfil ausente, nulo o no numerico vale 0: abre sin pulsar nada.
    for extra in ({}, {"espera_perfil": None}, {"espera_perfil": "abc"}):
        reset(token)
        set_tv(token, state="on", power_state="Active")
        result = service(
            "script/asistente_tele_youtube",
            {"entidad": TV, "video": "dQw4w9WgXcQ", **extra},
            token,
            want_response=True,
        )
        entries = calls(token)
        launches = [
            c for c in entries
            if c["service"] == "webostv.command"
            and c["data"].get("command") == "system.launcher/launch"
        ]
        check(
            f"YouTube con {extra!r} no pulsa ENTER",
            result.get("resultado") == "listo"
            and len(launches) == 1
            and not [c for c in entries if c["service"] == "webostv.button"],
            str(entries),
        )

    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "espera_perfil": 0},
        token,
        want_response=True,
    )
    entries = calls(token)
    launches = [
        c for c in entries
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "system.launcher/launch"
    ]
    enter = [c for c in entries if c["service"] == "webostv.button"]
    check(
        "YouTube espera_perfil=0 no pulsa ENTER",
        result.get("resultado") == "listo" and len(launches) == 1 and enter == [],
        str(entries),
    )

    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV},
        token,
        want_response=True,
    )
    check(
        "YouTube sin busqueda ni video no lanza ni pulsa",
        result.get("resultado") == "fallo" and calls(token) == [],
        str(calls(token)),
    )

    reset(token)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "corto", "espera_perfil": 1},
        token,
        want_response=True,
    )
    check(
        "YouTube video invalido no lanza ni pulsa",
        result.get("resultado") == "fallo" and calls(token) == [],
        str(result),
    )

    # Si el televisor estaba apagado, el mismo run lo enciende y suma 3 s.
    reset(token)
    set_tv(token, state="off", power_state="Power Off")
    started = time.time()
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "espera_perfil": 1},
        token,
        want_response=True,
    )
    elapsed = time.time() - started
    enter = [
        c for c in calls(token)
        if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
    ]
    check(
        "YouTube encendido suma 3 s al ENTER",
        result.get("resultado") == "listo" and len(enter) == 1 and elapsed >= 4.0,
        f"{elapsed:.2f}s",
    )
    set_tv(token, state="on", power_state="Active")

    # 5d. Altavoz Bluetooth (Echo): select_source antes del ENTER, sin repetir
    # si ya estaba conectado, y volumen minimo solo cuando hace falta.
    reset(token)
    set_tv(token, state="on", power_state="Active", fail_sound_output=False,
           volume_level=0.0)
    set_echo(token, source="TV", fail_select=False)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "altavoz": ECHO,
         "altavoz_fuente": ECHO_SOURCE, "salida_sonido": "bt_soundbar",
         "volumen_minimo": 0.2, "espera_perfil": 1},
        token,
        want_response=True,
    )
    entries = calls(token)
    selects = [
        (i, c) for i, c in enumerate(entries)
        if c["service"] == "media_player.select_source"
        and c["data"].get("entity_id") == ECHO
    ]
    enters = [
        i for i, c in enumerate(entries)
        if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
    ]
    check(
        "YouTube conecta el altavoz una sola vez con su fuente",
        result.get("resultado") == "listo"
        and len(selects) == 1
        and selects[0][1]["data"].get("source") == ECHO_SOURCE,
        str(selects),
    )
    check(
        "YouTube conecta el altavoz antes del ENTER",
        len(selects) == 1 and len(enters) == 1 and selects[0][0] < enters[0],
        f"{selects} {enters}",
    )
    volume = [
        c for c in entries
        if c["service"] == "media_player.volume_set"
        and c["data"].get("entity_id") == TV
    ]
    sound_indexes = [
        i for i, c in enumerate(entries)
        if c["service"] == "webostv.select_sound_output"
    ]
    volume_indexes = [
        i for i, c in enumerate(entries)
        if c["service"] == "media_player.volume_set"
        and c["data"].get("entity_id") == TV
    ]
    check(
        "YouTube sube el volumen al minimo cuando estaba en 0",
        len(volume) == 1
        and abs(float(volume[0]["data"].get("volume_level")) - 0.2) < 1e-6
        and len(sound_indexes) == 1
        and len(volume_indexes) == 1
        and sound_indexes[0] < volume_indexes[0],
        f"{volume} salida={sound_indexes}",
    )

    # Ya conectado: no se repite select_source, pero la apertura sigue igual.
    reset(token)
    set_echo(token, source=ECHO_SOURCE, fail_select=False)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "altavoz": ECHO,
         "altavoz_fuente": ECHO_SOURCE, "salida_sonido": "bt_soundbar",
         "espera_perfil": 1},
        token,
        want_response=True,
    )
    entries = calls(token)
    check(
        "YouTube no reconecta un altavoz ya conectado",
        result.get("resultado") == "listo"
        and not [
            c for c in entries if c["service"] == "media_player.select_source"
        ],
        str(entries),
    )

    # Campos incompletos: sin fuente no se intenta conectar; la app abre igual.
    for incomplete in (
        {"altavoz": ECHO},
        {"altavoz_fuente": ECHO_SOURCE},
        {"altavoz": "", "altavoz_fuente": ECHO_SOURCE},
        {"altavoz": ECHO, "altavoz_fuente": ""},
        {"altavoz": None, "altavoz_fuente": None},
    ):
        reset(token)
        set_echo(token, source="TV")
        result = service(
            "script/asistente_tele_youtube",
            {"entidad": TV, "video": "dQw4w9WgXcQ", **incomplete},
            token,
            want_response=True,
        )
        entries = calls(token)
        check(
            f"YouTube altavoz incompleto {incomplete!r} no conecta",
            result.get("resultado") == "listo"
            and not [
                c for c in entries if c["service"] == "media_player.select_source"
            ]
            and len([
                c for c in entries if c["service"] == "webostv.command"
            ]) >= 1,
            str(entries),
        )

    # Volumen: no se toca si ya esta sobre el minimo ni si no se pidio salida.
    reset(token)
    set_tv(token, volume_level=0.5)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "volumen_minimo": 0.2},
        token,
        want_response=True,
    )
    check(
        "YouTube no baja el volumen si ya supera el minimo",
        result.get("resultado") == "listo"
        and not [c for c in calls(token) if c["service"] == "media_player.volume_set"],
        str(calls(token)),
    )

    reset(token)
    set_tv(token, volume_level=0.0)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "volumen_minimo": 0.75},
        token,
        want_response=True,
    )
    volume = [
        c for c in calls(token) if c["service"] == "media_player.volume_set"
    ]
    check(
        "YouTube sube el volumen hasta el minimo pedido",
        len(volume) == 1
        and abs(float(volume[0]["data"].get("volume_level")) - 0.75) < 1e-6,
        str(volume),
    )

    reset(token)
    set_tv(token, volume_level=0.0)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "salida_sonido": "bt_soundbar",
         "volumen_minimo": "alto"},
        token,
        want_response=True,
    )
    volume = [
        c for c in calls(token) if c["service"] == "media_player.volume_set"
    ]
    check(
        "YouTube volumen_minimo no numerico cae a 0.2",
        len(volume) == 1
        and abs(float(volume[0]["data"].get("volume_level")) - 0.2) < 1e-6,
        str(volume),
    )

    reset(token)
    set_tv(token, volume_level=0.0)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ"},
        token,
        want_response=True,
    )
    check(
        "YouTube sin salida_sonido no toca el volumen",
        result.get("resultado") == "listo"
        and not [c for c in calls(token) if c["service"] == "media_player.volume_set"],
        str(calls(token)),
    )

    # Un fallo al conectar el altavoz no rompe la apertura: la app abre y el
    # ENTER sale; la espera acotada vence sin cortar el script.
    reset(token)
    set_tv(token, volume_level=0.5)
    set_echo(token, source="TV", fail_select=True)
    result = service(
        "script/asistente_tele_youtube",
        {"entidad": TV, "video": "dQw4w9WgXcQ", "altavoz": ECHO,
         "altavoz_fuente": ECHO_SOURCE, "salida_sonido": "bt_soundbar",
         "espera_perfil": 1},
        token,
        want_response=True,
    )
    entries = calls(token)
    check(
        "YouTube fallo del altavoz no rompe la apertura",
        result.get("resultado") == "listo"
        and len([
            c for c in entries if c["service"] == "webostv.command"
        ]) >= 1
        and len([
            c for c in entries
            if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
        ]) == 1,
        str(result),
    )
    set_echo(token, source="TV", fail_select=False)

    # 6. texto: int text, null enviar, false enviar, override texto_corto.
    reset(token)
    result = service(
        "script/asistente_tele_texto",
        {"entidad": TV, "texto": 1234, "texto_corto": "HACKED", "resultado": "listo"},
        token,
        want_response=True,
    )
    inserted = [
        c["data"].get("payload", {}).get("text")
        for c in calls(token)
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "com.webos.service.ime/insertText"
    ]
    check(
        "texto numerico se convierte a texto",
        result.get("resultado") == "listo"
        and len(inserted) == 1
        and isinstance(inserted[0], str)
        and inserted[0] == "1234",
        str(inserted),
    )
    check(
        "texto numerico sale como el mismo texto",
        isinstance(result.get("texto"), str) and result.get("texto") == "1234",
        str(result),
    )
    check("texto null enviar usa true", result.get("enviado") is True, str(result))

    # A numeric-looking string keeps every character; HA must not parse it.
    reset(token)
    result = service(
        "script/asistente_tele_texto",
        {"entidad": TV, "texto": "1.50"},
        token,
        want_response=True,
    )
    inserted = [
        c["data"].get("payload", {}).get("text")
        for c in calls(token)
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "com.webos.service.ime/insertText"
    ]
    check(
        "texto 1.50 se envia como texto exacto",
        result.get("resultado") == "listo"
        and len(inserted) == 1
        and isinstance(inserted[0], str)
        and inserted[0] == "1.50",
        str(inserted),
    )
    check(
        "texto 1.50 en la respuesta es el texto exacto",
        isinstance(result.get("texto"), str) and result.get("texto") == "1.50",
        str(result),
    )

    reset(token)
    result = service(
        "script/asistente_tele_texto",
        {"entidad": TV, "texto": "hola", "enviar": None},
        token,
        want_response=True,
    )
    enter = [
        c for c in calls(token)
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "com.webos.service.ime/sendEnterKey"
    ]
    check("enviar null no rompe y envia", result.get("enviado") is True and len(enter) == 1)

    reset(token)
    result = service(
        "script/asistente_tele_texto",
        {"entidad": TV, "texto": "hola", "enviar": False},
        token,
        want_response=True,
    )
    enter = [
        c for c in calls(token)
        if c["service"] == "webostv.command"
        and c["data"].get("command") == "com.webos.service.ime/sendEnterKey"
    ]
    check("enviar false no pulsa Enter", result.get("enviado") is False and not enter)

    # 7. Bad entities: null, list, int and a non-webostv media_player.
    for bad in (None, [TV], 123):
        result = press(token, entidad=bad, boton="ENTER")
        check(
            f"entidad invalida {bad!r} falla limpio",
            result.get("resultado") == "fallo"
            and result.get("motivo") == "televisor no disponible",
            str(result),
        )
    # Unknown strings resolve to the single webostv TV, including literals HA
    # might have stringified, and do not crash before the availability guard.
    for literal in ("123", "None", "True", "[1, 2]", "Tele del living"):
        reset(token)
        result = press(token, entidad=literal, boton="ENTER")
        entries = [
            c for c in calls(token)
            if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
        ]
        check(
            f"entidad desconocida {literal!r} usa el unico webostv",
            result.get("resultado") == "listo" and len(entries) == 1,
            str(result),
        )

    # Friendly names resolve to the matching media_player.
    for name in ("Stub TV", "  stub tv  ", "Stub", "TV"):
        reset(token)
        result = press(token, entidad=name, boton="ENTER")
        entries = [
            c for c in calls(token)
            if c["service"] == "webostv.button" and c["data"].get("button") == "ENTER"
        ]
        check(
            f"entidad por nombre {name!r} resuelve al televisor",
            result.get("resultado") == "listo" and len(entries) == 1,
            str(result),
        )

    reset(token)
    result = service(
        "script/asistente_tele_boton",
        {"entidad": "Other TV", "boton": "ENTER"},
        token,
        want_response=True,
    )
    check(
        "nombre exacto de otra integracion se rechaza",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "la entidad no es un televisor webOS",
        str(result),
    )
    check("nombre ajeno no pulsa", not calls(token), str(calls(token)))
    reset(token)
    result = service(
        "script/asistente_tele_boton",
        {"entidad": OTHER_TV, "boton": "ENTER"},
        token,
        want_response=True,
    )
    check(
        "media_player de otra integracion se rechaza",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "la entidad no es un televisor webOS",
        str(result),
    )
    check("no pulsa en una entidad ajena", not calls(token), str(calls(token)))

    # 8. reproductor: apagar ends off, encender on a TV that never turns on fails.
    set_tv(token, state="on", power_state="Active", never_on=False, never_off=False)
    result = service(
        "script/asistente_tele_reproductor",
        {"entidad": TV, "accion": "apagar"},
        token,
        want_response=True,
    )
    check("apagar listo y queda off", result.get("resultado") == "listo", str(result))

    set_tv(token, state="off", power_state="Power Off", never_on=True)
    result = service(
        "script/asistente_tele_reproductor",
        {"entidad": TV, "accion": "encender"},
        token,
        want_response=True,
        timeout=60,
    )
    check(
        "encender sin encendido real falla",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "el televisor no se encendio",
        str(result),
    )

    # 9. pantalla: already off is listo without a command; real change is listo.
    set_tv(token, state="on", power_state="Screen Off")
    reset(token)
    result = service(
        "script/asistente_tele_pantalla",
        {"entidad": TV, "estado": "apagar"},
        token,
        want_response=True,
    )
    commands = [
        c["data"].get("command")
        for c in calls(token)
        if c["service"] == "webostv.command"
    ]
    check(
        "pantalla ya apagada devuelve listo",
        result.get("resultado") == "listo"
        and result.get("motivo") == "la pantalla ya estaba apagada",
        str(result),
    )
    check(
        "pantalla ya apagada no manda turnOffScreen",
        "com.webos.service.tvpower/power/turnOffScreen" not in commands,
        str(commands),
    )

    set_tv(token, state="on", power_state="Active")
    reset(token)
    result = service(
        "script/asistente_tele_pantalla",
        {"entidad": TV, "estado": "apagar"},
        token,
        want_response=True,
    )
    commands = [
        c["data"].get("command")
        for c in calls(token)
        if c["service"] == "webostv.command"
    ]
    check("pantalla apagar listo", result.get("resultado") == "listo", str(result))
    check(
        "pantalla apagar manda turnOffScreen",
        "com.webos.service.tvpower/power/turnOffScreen" in commands,
        str(commands),
    )

    # Encender from "Screen Off" is a real change.
    set_tv(token, state="on", power_state="Screen Off", fail_power_state=0)
    reset(token)
    result = service(
        "script/asistente_tele_pantalla",
        {"entidad": TV, "estado": "encender"},
        token,
        want_response=True,
    )
    commands = [
        c["data"].get("command")
        for c in calls(token)
        if c["service"] == "webostv.command"
    ]
    check(
        "pantalla encender desde Screen Off listo",
        result.get("resultado") == "listo" and result.get("motivo") == "",
        str(result),
    )
    check(
        "pantalla encender manda turnOnScreen",
        "com.webos.service.tvpower/power/turnOnScreen" in commands,
        str(commands),
    )

    # If the first getPowerState fails, encender still sends the command and
    # judges by the read-back instead of claiming it was already on.
    set_tv(token, state="on", power_state="Screen Off", fail_power_state=1)
    reset(token)
    result = service(
        "script/asistente_tele_pantalla",
        {"entidad": TV, "estado": "encender"},
        token,
        want_response=True,
    )
    commands = [
        c["data"].get("command")
        for c in calls(token)
        if c["service"] == "webostv.command"
    ]
    check(
        "pantalla con lectura fallida envia turnOnScreen y confirma",
        result.get("resultado") == "listo"
        and "com.webos.service.tvpower/power/turnOnScreen" in commands,
        str(result) + " " + str(commands),
    )
    check(
        "pantalla con lectura fallida no dice que ya estaba encendida",
        result.get("motivo") != "la pantalla ya estaba encendida",
        str(result),
    )

    # If getPowerState always fails, the command still goes out and the result
    # is fallo: never "already on" without a positive read.
    set_tv(token, state="on", power_state="Screen Off", fail_power_state=99)
    reset(token)
    result = service(
        "script/asistente_tele_pantalla",
        {"entidad": TV, "estado": "encender"},
        token,
        want_response=True,
    )
    commands = [
        c["data"].get("command")
        for c in calls(token)
        if c["service"] == "webostv.command"
    ]
    check(
        "pantalla sin lectura de estado falla sin confirmar",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "no pude confirmar el cambio de pantalla",
        str(result),
    )
    check(
        "pantalla sin lectura igual manda turnOnScreen",
        "com.webos.service.tvpower/power/turnOnScreen" in commands,
        str(commands),
    )
    check(
        "pantalla sin lectura no dice que ya estaba encendida",
        result.get("motivo") != "la pantalla ya estaba encendida",
        str(result),
    )

    # 10. A normal encender works.
    set_tv(token, state="off", power_state="Power Off", never_on=False,
           fail_power_state=0)
    result = service(
        "script/asistente_tele_reproductor",
        {"entidad": TV, "accion": "encender"},
        token,
        want_response=True,
    )
    check("encender normal listo", result.get("resultado") == "listo", str(result))

    # 11a. Tras reiniciar HA turn_on puede no estar soportado al principio y
    # estarlo unos segundos despues: el script reintenta y deja la tele on.
    set_tv(
        token,
        state="off",
        power_state="Power Off",
        never_on=False,
        soporta_turn_on=True,
        turn_on_delay=2,
    )
    reset(token)
    result = service(
        "script/asistente_tele_reproductor",
        {"entidad": TV, "accion": "encender"},
        token,
        want_response=True,
        timeout=60,
    )
    intentos = [
        c for c in calls(token) if c["service"] == "media_player.turn_on"
    ]
    check(
        "encender reintenta y termina listo con la tele encendida",
        result.get("resultado") == "listo" and result.get("motivo") == "",
        str(result),
    )
    check(
        "encender reintenta turn_on cuando aun no esta soportado",
        len(intentos) >= 2,
        str(intentos),
    )

    # 11b. Si turn_on nunca llega a estar soportado, termina con el fallo
    # honesto de siempre y sin error de script, tras reintentar acotado.
    set_tv(
        token,
        state="off",
        power_state="Power Off",
        never_on=False,
        soporta_turn_on=False,
    )
    reset(token)
    result = service(
        "script/asistente_tele_reproductor",
        {"entidad": TV, "accion": "encender"},
        token,
        want_response=True,
        timeout=60,
    )
    intentos = [
        c for c in calls(token) if c["service"] == "media_player.turn_on"
    ]
    check(
        "encender sin TURN_ON termina con fallo honesto",
        result.get("resultado") == "fallo"
        and result.get("motivo") == "el televisor no se encendio",
        str(result),
    )
    check(
        "sin TURN_ON reintenta turn_on y no se rinde a la primera",
        len(intentos) >= 2,
        str(intentos),
    )
    set_tv(
        token,
        state="on",
        power_state="Active",
        soporta_turn_on=True,
        turn_on_delay=0,
    )

    failed = [item for item in results if not item[0]]
    print()
    print(f"{len(results) - len(failed)}/{len(results)} checks passed")
    if failed:
        for _, name, detail in failed:
            print(f"FAILED: {name} :: {detail}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
