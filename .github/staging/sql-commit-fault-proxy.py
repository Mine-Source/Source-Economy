#!/usr/bin/env python3
"""Small one-shot MySQL protocol proxy for deterministic COMMIT fault injection."""
import pathlib
import socket
import socketserver
import sys
import threading
import time

LISTEN_PORT = int(sys.argv[1])
UPSTREAM_PORT = int(sys.argv[2])
CONTROL = pathlib.Path(sys.argv[3])
LOG = pathlib.Path(sys.argv[4])


def log(message):
    with LOG.open("a", encoding="utf-8") as stream:
        stream.write(f"{time.time():.3f} {message}\n")
        stream.flush()


def close_socket(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    try:
        sock.close()
    except OSError:
        pass


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        client = self.request
        try:
            upstream = socket.create_connection(("127.0.0.1", UPSTREAM_PORT), timeout=10)
        except OSError as error:
            log(f"UPSTREAM_CONNECT_FAILED {error}")
            return
        state = {"target_seen": False, "drop_response": False, "closed": False}
        lock = threading.Lock()

        def stop_pair():
            with lock:
                if state["closed"]:
                    return
                state["closed"] = True
            close_socket(client)
            close_socket(upstream)

        def client_to_server():
            buffer = b""
            try:
                while True:
                    chunk = client.recv(65536)
                    if not chunk:
                        break
                    buffer += chunk
                    while len(buffer) >= 4:
                        payload_length = int.from_bytes(buffer[:3], "little")
                        packet_length = payload_length + 4
                        if len(buffer) < packet_length:
                            break
                        packet = buffer[:packet_length]
                        buffer = buffer[packet_length:]
                        payload = packet[4:]
                        if (b"ci-network-before-commit-operation" in payload
                                or b"ci-network-ambiguous-commit-operation" in payload):
                            state["target_seen"] = True
                        is_commit = (len(payload) > 1 and payload[0] == 0x03
                                     and payload[1:].strip().rstrip(b";").upper() == b"COMMIT")
                        if is_commit and state["target_seen"]:
                            mode = ""
                            try:
                                mode = CONTROL.read_text(encoding="utf-8").strip()
                            except FileNotFoundError:
                                pass
                            if mode == "drop_commit_request":
                                CONTROL.unlink(missing_ok=True)
                                log("COMMIT_REQUEST_DROPPED")
                                stop_pair()
                                return
                            if mode == "drop_commit_response":
                                CONTROL.unlink(missing_ok=True)
                                state["drop_response"] = True
                                log("COMMIT_REQUEST_FORWARDED")
                        upstream.sendall(packet)
                    # A partial packet is retained until its complete MySQL frame arrives.
            except OSError:
                pass
            finally:
                stop_pair()

        def server_to_client():
            try:
                while True:
                    chunk = upstream.recv(65536)
                    if not chunk:
                        break
                    if state["drop_response"]:
                        log("COMMIT_RESPONSE_DROPPED")
                        stop_pair()
                        return
                    client.sendall(chunk)
            except OSError:
                pass
            finally:
                stop_pair()

        first = threading.Thread(target=client_to_server, daemon=True)
        second = threading.Thread(target=server_to_client, daemon=True)
        first.start()
        second.start()
        first.join()
        second.join()


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    LOG.parent.mkdir(parents=True, exist_ok=True)
    log(f"PROXY_READY listen={LISTEN_PORT} upstream={UPSTREAM_PORT}")
    with Server(("127.0.0.1", LISTEN_PORT), Handler) as server:
        server.serve_forever()
