"""Deny Python socket/DNS use while performing offline source validation."""
from contextlib import contextmanager
import socket


class NetworkDenied(RuntimeError):
    pass


@contextmanager
def deny_network():
    attempts = []

    def denied(*args, **kwargs):
        attempts.append(True)
        raise NetworkDenied("Offline validation forbids network access")

    targets = ((socket, "getaddrinfo"), (socket, "gethostbyname"), (socket, "gethostbyname_ex"),
               (socket, "gethostbyaddr"), (socket, "getnameinfo"), (socket, "create_connection"),
               (socket.socket, "connect"), (socket.socket, "connect_ex"),
               (socket.socket, "sendto"), (socket.socket, "sendmsg"))
    originals = [(owner, name, getattr(owner, name)) for owner, name in targets if hasattr(owner, name)]
    try:
        for owner, name, _ in originals:
            setattr(owner, name, denied)
        yield attempts
    finally:
        for owner, name, value in originals:
            setattr(owner, name, value)
