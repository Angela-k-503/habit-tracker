from __future__ import annotations

import hmac
import ipaddress
import os
from urllib.parse import urlsplit

from flask import Flask, jsonify, request

from .config import CONFIG


def local_browser_request() -> bool:
    try:
        if not ipaddress.ip_address(request.remote_addr or "").is_loopback:
            return False
    except ValueError:
        return False
    host = request.host
    if urlsplit("//" + host).hostname not in CONFIG["security"]["loopback_hosts"]:
        return False
    origin = request.headers.get("Origin")
    return origin is None or hmac.compare_digest(origin, f"{request.scheme}://{host}")


def configure_security(app: Flask) -> None:
    security = CONFIG["security"]
    app.config.update(
        SESSION_COOKIE_HTTPONLY=security["session_cookie_http_only"],
        SESSION_COOKIE_SECURE=security["session_cookie_secure"],
        SESSION_COOKIE_SAMESITE=security["session_cookie_same_site"],
        SECRET_KEY=os.environ.get(security["session_key_env"]) or os.urandom(32),
    )
    token = os.environ.get(security["token_env"], "").strip()

    @app.before_request
    def protect_api():
        if not request.path.startswith("/api/"):
            return None
        if request.method in {"POST", "PUT", "PATCH", "DELETE"}:
            if security["require_requested_with"] and request.headers.get("X-Requested-With") != "XMLHttpRequest":
                return jsonify(error="X-Requested-With header is required."), 400
            if security["require_json_writes"] and request.mimetype != "application/json":
                return jsonify(error="Content-Type must be application/json."), 415
        if request.path == "/api/health":
            return None
        authorization = request.headers.get("Authorization", "")
        if token and hmac.compare_digest(authorization, f"Bearer {token}"):
            return None
        if local_browser_request():
            return None
        return jsonify(error="Valid tracker token required."), 401

    @app.after_request
    def security_headers(response):
        response.headers["Content-Security-Policy"] = security["content_security_policy"]
        response.headers["X-Content-Type-Options"] = security["content_type_options"]
        response.headers["Referrer-Policy"] = security["referrer_policy"]
        if security["api_no_store"] and request.path.startswith("/api/"):
            response.headers["Cache-Control"] = "no-store"
        return response
