"""Brain-side executor client (plan 8.4) and the key/IR/CEC tables the executor lacks.

    from remotetv.execclient import SocketExecutorClient, NullExecutorClient, make_executor_client
"""
from .client import NullExecutorClient, SocketExecutorClient, delivery_of
from .executor_ops import ExecutorOps


def make_executor_client(socket_path: str | None):
    """SocketExecutorClient if a socket path is configured, else NullExecutorClient (arm B)."""
    return SocketExecutorClient(socket_path) if socket_path else NullExecutorClient()


__all__ = ["SocketExecutorClient", "NullExecutorClient", "ExecutorOps", "delivery_of",
           "make_executor_client"]
