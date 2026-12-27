# Imagen de Core. No sustituye a la de Home Assistant.
# El secreto y la configuración se montan al correr, no se copian aquí.

FROM python:3.13-slim-bookworm@sha256:e7eb637a371cde6969075753238611dfda78dc9eeea4b5790708ebf4f1addee7

COPY --from=ghcr.io/astral-sh/uv:0.11.8@sha256:3b7b60a81d3c57ef471703e5c83fd4aaa33abcd403596fb22ab07db85ae91347 /uv /uvx /bin/

WORKDIR /app
COPY pyproject.toml uv.lock ./
COPY nucleo ./nucleo
RUN uv sync --frozen --no-dev --no-cache

ENV PATH="/app/.venv/bin:$PATH"
ARG CORE_UID=10001
ARG CORE_GID=10001
USER ${CORE_UID}:${CORE_GID}
EXPOSE 8443
ENTRYPOINT ["nucleo", "--config", "/run/config/config.toml"]
