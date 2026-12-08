"""Authentication middleware for requests routed through the API gateway."""

import hmac
import logging
import os

from fastapi import Request
from fastapi.responses import JSONResponse
from starlette.middleware.base import BaseHTTPMiddleware

log = logging.getLogger("forecast-service.security")

VALID_ROLES = {"ADMIN", "OC", "MDS", "SADA", "SYSTEM"}
GATEWAY_INTERNAL_SECRET = os.environ.get("GATEWAY_INTERNAL_SECRET", "")


def _reject(message: str) -> JSONResponse:
    return JSONResponse(
        status_code=401,
        content={"status": 401, "error": "Unauthorized", "message": message},
    )


class GatewayHeaderAuthenticationMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        path = request.url.path

        # Only the process health probe is public. API documentation and all
        # business endpoints require the trusted gateway identity.
        if path == "/health":
            return await call_next(request)

        if not GATEWAY_INTERNAL_SECRET:
            log.error("GATEWAY_INTERNAL_SECRET is not configured; rejecting protected request")
            return _reject("Gateway authentication is not configured")

        presented = request.headers.get("X-Gateway-Secret", "")
        if not hmac.compare_digest(GATEWAY_INTERNAL_SECRET, presented):
            log.warning("Rejected request to %s: invalid gateway secret", path)
            return _reject("Missing or incorrect gateway secret")

        user_id = request.headers.get("X-User-Id", "").strip()
        role = request.headers.get("X-User-Role", "").strip().upper()
        if role.startswith("ROLE_"):
            role = role[5:]

        if not user_id:
            return _reject("Missing user identity")
        if role not in VALID_ROLES:
            return _reject("Missing or invalid role")

        request.state.user_id = user_id
        request.state.user_role = role
        return await call_next(request)
