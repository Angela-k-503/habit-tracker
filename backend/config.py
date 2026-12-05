from __future__ import annotations

import tomllib
from pathlib import Path
from typing import Any


ROOT = Path(__file__).resolve().parents[1]
CONFIG_DIR = ROOT / "config"


def _read_config_file(name: str) -> dict[str, Any]:
    path = CONFIG_DIR / name
    with path.open("rb") as file:
        data = tomllib.load(file)
    if len(data) != 1 or not isinstance(next(iter(data.values())), dict):
        raise ValueError(f"{path} must contain exactly one TOML table.")
    return next(iter(data.values()))


def load_config() -> dict[str, dict[str, Any]]:
    app = _read_config_file("app.toml")
    database = _read_config_file("database.toml")
    security = _read_config_file("security.toml")

    if not isinstance(app.get("host"), str) or not app["host"].strip():
        raise ValueError("config/app.toml must define a non-empty app.host.")
    if type(app.get("port")) is not int or not 1 <= app["port"] <= 65535:
        raise ValueError("config/app.toml app.port must be between 1 and 65535.")
    if type(app.get("debug")) is not bool:
        raise ValueError("config/app.toml app.debug must be a boolean.")
    if not isinstance(database.get("path"), str) or not database["path"].strip():
        raise ValueError("config/database.toml must define a non-empty database.path.")
    if type(database.get("timeout_seconds")) not in (int, float) or database["timeout_seconds"] < 0:
        raise ValueError("config/database.toml database.timeout_seconds must be non-negative.")
    if type(database.get("foreign_keys")) is not bool:
        raise ValueError("config/database.toml database.foreign_keys must be a boolean.")
    if not isinstance(security.get("token_env"), str) or not security["token_env"].strip():
        raise ValueError("config/security.toml must define security.token_env.")
    if not isinstance(security.get("session_key_env"), str) or not security["session_key_env"].strip():
        raise ValueError("config/security.toml must define security.session_key_env.")
    if not isinstance(security.get("loopback_hosts"), list) or not all(
        isinstance(host, str) and host for host in security["loopback_hosts"]
    ):
        raise ValueError("config/security.toml security.loopback_hosts must be a list of host names.")
    if not isinstance(security.get("content_security_policy"), str) or not security["content_security_policy"]:
        raise ValueError("config/security.toml must define security.content_security_policy.")
    if not isinstance(security.get("content_type_options"), str) or not security["content_type_options"]:
        raise ValueError("config/security.toml must define security.content_type_options.")
    if not isinstance(security.get("referrer_policy"), str) or not security["referrer_policy"]:
        raise ValueError("config/security.toml must define security.referrer_policy.")
    for key in (
        "session_cookie_http_only",
        "session_cookie_secure",
        "api_no_store",
        "require_requested_with",
        "require_json_writes",
    ):
        if type(security.get(key)) is not bool:
            raise ValueError(f"config/security.toml security.{key} must be a boolean.")
    if security.get("session_cookie_same_site") not in {"Strict", "Lax", "None"}:
        raise ValueError("config/security.toml security.session_cookie_same_site must be Strict, Lax, or None.")

    return {"app": app, "database": database, "security": security}


CONFIG = load_config()
