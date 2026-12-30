"""Local TCP relay: PC port -> phone's adb shell -> camera RTSP (for diagnostics only)."""
import socket, subprocess, sys, threading
ADB = r"E:/RGBT摄像/.toolchain/android-sdk/platform-tools/adb.exe"
SERIAL = "10.19.105.130:5555"
LISTEN = ("127.0.0.1", int(sys.argv[1]) if len(sys.argv) > 1 else 18554)
TARGET = (sys.argv[2], sys.argv[3]) if len(sys.argv) > 3 else ("192.168.127.203", "554")

def handle(client):
    proc = subprocess.Popen([ADB, "-s", SERIAL, "shell", f"nc {TARGET[0]} {TARGET[1]}"],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
    def c2p():
        try:
            while True:
                d = client.recv(65536)
                if not d: break
                proc.stdin.write(d); proc.stdin.flush()
        except Exception: pass
        try: proc.stdin.close()
        except Exception: pass
    def p2c():
        import os
        try:
            while True:
                d = os.read(proc.stdout.fileno(), 65536)
                if not d: break
                client.sendall(d)
        except Exception: pass
        try: client.shutdown(socket.SHUT_WR)
        except Exception: pass
    threading.Thread(target=c2p, daemon=True).start()
    threading.Thread(target=p2c, daemon=True).start()

srv = socket.socket(); srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(LISTEN); srv.listen(8)
print("relay listening", LISTEN, "->", TARGET, flush=True)
while True:
    c, _ = srv.accept()
    threading.Thread(target=handle, args=(c,), daemon=True).start()
