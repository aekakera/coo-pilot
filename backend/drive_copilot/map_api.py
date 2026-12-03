"""Server-side 2GIS raster tiles and point-to-point driving routes."""

import json
import math
import os
import re
import struct
import time
from collections import deque
from threading import BoundedSemaphore, Lock
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request as UpstreamRequest, build_opener

from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.routing import APIRoute
from pydantic import BaseModel, Field

from .http_access import same_origin


RASTER_URL = "https://tile0.maps.2gis.com/v2/tiles"
ROUTING_URL = "https://routing.api.2gis.com/routing/7.0.0/global"
RASTER_TILE_LIMIT = 512 * 1024
ROUTE_BODY_LIMIT = 2_000_000
MAX_ROUTE_POINTS = 30_000
ROUTES_PER_MINUTE = 60
NO_ROUTE = {"ATTRACT_FAIL", "POINT_EXCLUDED", "ROUTE_DOES_NOT_EXISTS", "ROUTE_NOT_FOUND"}
LINESTRING = re.compile(r"LINESTRING(?:\s+Z)?\s*\(([^()]*)\)", re.IGNORECASE)
PNG_HEADER = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR"


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_open_upstream = build_opener(_NoRedirect()).open


class Point(BaseModel, strict=True, extra="forbid"):
    lat: float = Field(ge=-90, le=90, allow_inf_nan=False)
    lon: float = Field(ge=-180, le=180, allow_inf_nan=False)


class RouteRequest(BaseModel, extra="forbid"):
    points: list[Point] = Field(min_length=2, max_length=2)


class MapRequestRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def validate(request: Request):
            try:
                return await handler(request)
            except RequestValidationError:
                raise HTTPException(422, "Проверьте координаты карты.") from None

        return validate


def _read(url: str, *, key: str, limit: int, body: dict | None = None) -> bytes:
    headers = {"User-Agent": "DriveCopilot/1.0"}
    if body is not None:
        headers.update({"Content-Type": "application/json", "Accept": "application/json"})
    request = UpstreamRequest(url + "?" + urlencode({"key": key}), headers=headers,
                              data=json.dumps(body).encode() if body is not None else None)
    with _open_upstream(request, timeout=6) as response:
        payload = response.read(limit + 1)
    if len(payload) > limit:
        raise ValueError("Oversize map response")
    return payload


def _route_result(payload: dict) -> dict:
    status = payload["status"]
    if status in NO_ROUTE:
        raise HTTPException(404, "Маршрут между этими точками не найден.")
    if status != "OK":
        raise ValueError("Unsuccessful route response")
    route = payload["result"][0]
    distance, duration = route["total_distance"], route["total_duration"]
    if (type(distance) not in (int, float) or type(duration) not in (int, float)
            or not math.isfinite(distance) or not math.isfinite(duration) or distance <= 0 or duration < 0):
        raise ValueError("Invalid route metrics")

    points = []
    for maneuver in route["maneuvers"]:
        path = maneuver.get("outcoming_path")
        if path is None:
            continue
        for segment in path["geometry"]:
            selection = LINESTRING.fullmatch(segment["selection"].strip())
            if selection is None:
                raise ValueError("Invalid route geometry")
            for coordinate in selection[1].split(","):
                axes = coordinate.split()
                if len(axes) not in (2, 3):
                    raise ValueError("Invalid route coordinates")
                lon, lat = map(float, axes[:2])
                if not (-90 <= lat <= 90 and -180 <= lon <= 180):
                    raise ValueError("Invalid route coordinates")
                point = (lat, lon)
                if not points or point != points[-1]:
                    points.append(point)
                    if len(points) > MAX_ROUTE_POINTS:
                        raise ValueError("Too many route points")
    if len(points) < 2:
        raise ValueError("Missing driving geometry")
    return {"provider": "2gis", "points": points, "distance_m": distance, "duration_s": duration}


class TwoGisMaps:
    def __init__(self):
        self._raster_key = os.getenv("DRIVE_2GIS_RASTER_KEY", "").strip()
        self._routing_key = os.getenv("DRIVE_2GIS_ROUTING_KEY", "").strip() or self._raster_key
        self._route_slots = BoundedSemaphore(4)
        self._route_lock = Lock()
        self._route_times = deque()

    def diagnostics(self) -> dict:
        return {"map_provider": "2gis" if self._raster_key else "osm",
                "route_provider": "2gis" if self._routing_key else "osrm"}

    def tile(self, zoom: int, x: int, y: int, hd: bool) -> bytes:
        if not self._raster_key or not (2 <= zoom <= 19 and 0 <= x < 2**zoom and 0 <= y < 2**zoom):
            raise HTTPException(404, "Тайл карты недоступен.")
        tileset, size = ("online_hd", 512) if hd else ("online_sd", 256)
        url = f"{RASTER_URL}/{tileset}/{zoom}/{x}/{y}.png"
        try:
            image = _read(url, key=self._raster_key, limit=RASTER_TILE_LIMIT)
            if not image.startswith(PNG_HEADER + struct.pack(">II", size, size)):
                raise ValueError("Invalid raster tile")
        except HTTPError as error:
            error.close()
            raise HTTPException(502, "2ГИС не загрузил карту.") from None
        except (OSError, ValueError):
            raise HTTPException(502, "2ГИС не загрузил карту.") from None
        return image

    def route(self, points: list[Point]) -> dict:
        if not self._routing_key:
            raise HTTPException(503, "Маршруты 2ГИС пока не подключены.")
        if points[0] == points[1]:
            raise HTTPException(422, "Выберите две разные точки маршрута.")
        if not self._route_slots.acquire(blocking=False):
            raise HTTPException(429, "Маршрутизатор занят. Повторите через несколько секунд.",
                                headers={"Retry-After": "3"})
        try:
            with self._route_lock:
                now = time.monotonic()
                while self._route_times and self._route_times[0] <= now - 60:
                    self._route_times.popleft()
                if len(self._route_times) >= ROUTES_PER_MINUTE:
                    raise HTTPException(429, "Лимит маршрутов исчерпан. Повторите через минуту.",
                                        headers={"Retry-After": "60"})
                self._route_times.append(now)
            body = {"points": [{"type": "stop", "lat": point.lat, "lon": point.lon} for point in points],
                    "transport": "driving", "output": "detailed", "route_mode": "shortest", "locale": "ru",
                    "alternative": 0, "save_route": False}
            return _route_result(json.loads(_read(ROUTING_URL, key=self._routing_key, limit=ROUTE_BODY_LIMIT, body=body)))
        except HTTPError as error:
            error.close()
            if error.code == 429:
                raise HTTPException(429, "Лимит 2ГИС исчерпан. Повторите через минуту.",
                                    headers={"Retry-After": "60"}) from None
            raise HTTPException(502, "2ГИС сейчас не может построить маршрут.") from None
        except URLError as error:
            if isinstance(error.reason, TimeoutError):
                raise HTTPException(504, "2ГИС не ответил вовремя. Повторите запрос.") from None
            raise HTTPException(502, "2ГИС сейчас не может построить маршрут.") from None
        except TimeoutError:
            raise HTTPException(504, "2ГИС не ответил вовремя. Повторите запрос.") from None
        except (OSError, ValueError, TypeError, KeyError, IndexError, AttributeError, OverflowError, RecursionError):
            raise HTTPException(502, "2ГИС вернул неполный маршрут.") from None
        finally:
            self._route_slots.release()


def make_router(route_allowed):
    router = APIRouter(prefix="/api/map", route_class=MapRequestRoute)

    @router.get("/tiles/{zoom}/{x}/{y}.png", include_in_schema=False)
    def map_tile(request: Request, zoom: int, x: int, y: int, hd: bool = False):
        image = request.app.state.maps.tile(zoom, x, y, hd)
        return Response(image, media_type="image/png", headers={"Cache-Control": "private, max-age=300"})

    @router.post("/route")
    def map_route(query: RouteRequest, request: Request, response: Response):
        if not same_origin(request.headers):
            raise HTTPException(403, "Недопустимый источник запроса.")
        if not route_allowed(request):
            raise HTTPException(403, "Дорожные маршруты 2ГИС доступны в учебной смене.")
        response.headers["Cache-Control"] = "no-store"
        return request.app.state.maps.route(query.points)

    return router
