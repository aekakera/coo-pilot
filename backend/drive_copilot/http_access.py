"""Shared access check for same-origin UI requests and native clients."""

from urllib.parse import urlsplit


def same_origin(headers):
    origin = headers.get("origin")
    if origin is None:
        return True
    try:
        source = urlsplit(origin)
        return (source.scheme in {"http", "https"} and bool(source.netloc)
                and source.netloc.casefold() == (headers.get("host") or "").casefold()
                and not (source.path or source.query or source.fragment))
    except ValueError:
        return False
