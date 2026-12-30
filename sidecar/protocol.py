"""Frames: 4-byte big-endian length (type byte + payload) | 1-byte type | payload. JSON frames carry UTF-8 JSON.
Binary frames carry: 4-byte BE header length | JSON header | raw arrays, each array described in header["arrays"] as
[name, dtype, shape] in order (dtypes are big-endian)."""
import json, socket, struct, threading
import numpy as np

HELLO, TERRAIN_REQ, TERRAIN, PLAYER, TIME, FIELDS, STATUS, BYE, CONFIG = range(1, 10)
NAMES = {v: k for k, v in dict(HELLO=HELLO, TERRAIN_REQ=TERRAIN_REQ, TERRAIN=TERRAIN, PLAYER=PLAYER, TIME=TIME,
                                FIELDS=FIELDS, STATUS=STATUS, BYE=BYE, CONFIG=CONFIG).items()}
MAX_FRAME = 256 << 20


def _recv_exact(sock, n):
    buf = bytearray(n); view = memoryview(buf); got = 0
    while got < n:
        k = sock.recv_into(view[got:], n - got)
        if k == 0:
            raise ConnectionError("peer closed")
        got += k
    return bytes(buf)


def read_frame(sock):
    (n,) = struct.unpack(">I", _recv_exact(sock, 4))
    if not 1 <= n <= MAX_FRAME:
        raise ConnectionError(f"bad frame length {n}")
    body = _recv_exact(sock, n)
    return body[0], body[1:]


def decode_json(payload):
    return json.loads(payload.decode("utf-8"))


def decode_binary(payload):
    (hl,) = struct.unpack(">I", payload[:4])
    head = json.loads(payload[4:4 + hl].decode("utf-8")); off = 4 + hl; arrays = {}
    for name, dt, shape in head.get("arrays", []):
        dtype = np.dtype(dt); cnt = int(np.prod(shape)); nb = cnt * dtype.itemsize
        arrays[name] = np.frombuffer(payload[off:off + nb], dtype=dtype).reshape(shape); off += nb
    return head, arrays


class Conn:
    def __init__(self, sock):
        self.sock = sock; self.lock = threading.Lock()
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def _send(self, typ, payload):
        with self.lock:
            self.sock.sendall(struct.pack(">IB", len(payload) + 1, typ) + payload)

    def send_json(self, typ, obj):
        self._send(typ, json.dumps(obj, separators=(",", ":")).encode("utf-8"))

    def send_binary(self, typ, head, arrays):
        """arrays: list of (name, ndarray); converted to big-endian."""
        parts, desc = [], []
        for name, a in arrays:
            a = np.ascontiguousarray(a); be = a.astype(a.dtype.newbyteorder(">"), copy=False)
            desc.append([name, be.dtype.str, list(a.shape)]); parts.append(be.tobytes())
        h = json.dumps({**head, "arrays": desc}, separators=(",", ":")).encode("utf-8")
        self._send(typ, struct.pack(">I", len(h)) + h + b"".join(parts))

    def read(self):
        return read_frame(self.sock)
