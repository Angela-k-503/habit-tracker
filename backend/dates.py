from __future__ import annotations

from datetime import date


def validate_day(value: object, field: str = "date") -> str:
    if not isinstance(value, str):
        raise ValueError(f"{field} must use YYYY-MM-DD format.")
    try:
        parsed = date.fromisoformat(value)
    except ValueError as exc:
        raise ValueError(f"{field} must use YYYY-MM-DD format.") from exc
    if parsed.isoformat() != value:
        raise ValueError(f"{field} must use YYYY-MM-DD format.")
    return value
