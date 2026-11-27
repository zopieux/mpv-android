#!/usr/bin/env python3
"""Simulated UPnP MediaServer and SMB2+NetBIOS servers for local and E2E testing."""

import argparse
import functools
import http.server
import json
import mimetypes
import os
import signal
import socket
import socketserver
import struct
import sys
import tempfile
import threading
import time
import urllib.parse
import xml.etree.ElementTree as ET
from pathlib import Path


MIN_JPEG_BYTES = bytes.fromhex(
    "ffd8ffe000104a46494600010101004800480000"
    "ffdb004300030202020202030202020303030304"
    "060404040404080606050609080a0a090809090a"
    "0c0f0c0a0b0e0b09090d110d0e0f101011100a0c"
    "12131210130f101010ffc0000b08000100010101"
    "1100ffc400140001000000000000000000000000"
    "00000009ffc40014100100000000000000000000"
    "000000000000ffda0008010100003f00d2cf20ffd9"
)

MEDIA_EXTS = {
    ".mp4", ".m4v", ".mkv", ".webm", ".avi", ".mov", ".ts", ".m2ts", ".mp3", ".flac", ".ogg", ".opus", ".m4a",
}
THUMB_EXTS = (".jpg", ".jpeg", ".png", ".webp", ".tbn")


def pick_free_tcp_port(host: str) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind((host, 0))
        return s.getsockname()[1]


def pick_free_udp_port(host: str) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.bind((host, 0))
        return s.getsockname()[1]


def seed_media_tree(root: Path) -> None:
    root.mkdir(parents=True, exist_ok=True)
    alpha = root / "AlphaFolder"
    zeta = root / "ZetaFolder"
    alpha.mkdir(exist_ok=True)
    zeta.mkdir(exist_ok=True)

    now = time.time()

    def write_seeded(path: Path, payload: bytes, age_secs: int) -> None:
        path.write_bytes(payload)
        ts = now - age_secs
        os.utime(path, (ts, ts))

    # Deterministic byte patterns allow E2E tests to verify exact Range offsets.
    huge_payload = bytes((i % 251) for i in range(262144))
    older_payload = b"OLDER-MP4-HEADER-" + bytes((i % 199) for i in range(4096))
    nested_payload = b"NESTED-MKV-STREAM-" + bytes((i % 173) for i in range(8192))
    sub_payload = b"ZETA-CLIP-" + bytes((i % 131) for i in range(2048))

    write_seeded(root / "older_clip.mp4", older_payload, 7200)
    write_seeded(root / "older_clip.jpg", MIN_JPEG_BYTES + b"older", 7200)
    write_seeded(root / "older_clip.en.srt", b"1\n00:00:00,000 --> 00:00:02,000\nHello SMB\n", 7200)
    write_seeded(root / "newer_huge.mkv", huge_payload, 3600)
    write_seeded(root / "newer_huge.jpg", MIN_JPEG_BYTES + b"newer", 3600)
    write_seeded(root / "notes.nfo", b"<movie><title>Ignored</title></movie>", 3600)

    write_seeded(alpha / "folder.jpg", MIN_JPEG_BYTES + b"alpha-folder", 5000)
    write_seeded(alpha / "nested_movie.mkv", nested_payload, 5000)
    write_seeded(alpha / "nested_movie.jpg", MIN_JPEG_BYTES + b"nested", 5000)
    write_seeded(alpha / "nested_movie.srt", b"1\n00:00:00,000 --> 00:00:01,500\nNested Sub\n", 5000)
    os.utime(alpha, (now - 5400, now - 5400))

    write_seeded(zeta / "sub_clip.mp4", sub_payload, 1800)
    os.utime(zeta, (now - 1800, now - 1800))


def xml_escape(s: str) -> str:
    return (
        s.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"', "&quot;")
        .replace("'", "&apos;")
    )


def find_sidecar_thumb(path: Path) -> Path | None:
    if path.is_dir():
        for name in ("folder.jpg", "folder.png", "poster.jpg", "cover.jpg", "thumb.jpg"):
            cand = path / name
            if cand.is_file():
                return cand
        return None
    stem = path.stem
    for ext in THUMB_EXTS:
        cand = path.with_name(stem + ext)
        if cand.is_file():
            return cand
    return None


class UpnpState:
    def __init__(self, root_dir: Path, friendly_name: str, bind_ip: str):
        self.root_dir = root_dir.resolve()
        self.friendly_name = friendly_name
        self.bind_ip = bind_ip
        self.http_port = 0
        self.udn = "uuid:11111111-2222-3333-4444-555555555555"
        self.lock = threading.Lock()
        self.stats = {"browse_calls": 0, "thumb_calls": 0, "media_calls": 0}

    def base_url(self) -> str:
        return f"http://{self.bind_ip}:{self.http_port}"

    def resolve_object_path(self, object_id: str) -> Path | None:
        if object_id == "0":
            return self.root_dir
        rel = urllib.parse.unquote(object_id)
        cand = (self.root_dir / rel).resolve()
        try:
            cand.relative_to(self.root_dir)
        except ValueError:
            return None
        return cand if cand.exists() else None


class UpnpHttpHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        return

    @property
    def state(self) -> UpnpState:
        return self.server.upnp_state

    def do_HEAD(self):
        self._serve_get_or_head(head_only=True)

    def do_GET(self):
        self._serve_get_or_head(head_only=False)

    def _serve_get_or_head(self, head_only: bool):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/desc.xml":
            body = self._build_desc_xml().encode("utf-8")
            self._send_bytes(200, "text/xml; charset=utf-8", body, head_only)
            return
        if parsed.path == "/stats":
            with self.state.lock:
                body = json.dumps(self.state.stats).encode("utf-8")
            self._send_bytes(200, "application/json", body, head_only)
            return
        if parsed.path == "/icon.jpg":
            self._send_bytes(200, "image/jpeg", MIN_JPEG_BYTES, head_only)
            return
        if parsed.path.startswith("/thumb/"):
            with self.state.lock:
                self.state.stats["thumb_calls"] += 1
            rel = urllib.parse.unquote(parsed.path[len("/thumb/"):])
            target = (self.state.root_dir / rel).resolve()
            if not self._inside_root(target) or not target.is_file():
                self._send_bytes(404, "text/plain", b"Not Found", head_only)
                return
            self._send_bytes(200, "image/jpeg", target.read_bytes(), head_only)
            return
        if parsed.path.startswith("/media/"):
            with self.state.lock:
                self.state.stats["media_calls"] += 1
            rel = urllib.parse.unquote(parsed.path[len("/media/"):])
            target = (self.state.root_dir / rel).resolve()
            if not self._inside_root(target) or not target.is_file():
                self._send_bytes(404, "text/plain", b"Not Found", head_only)
                return
            self._serve_file_range(target, head_only)
            return
        self._send_bytes(404, "text/plain", b"Not Found", head_only)

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path != "/ctl/ContentDir":
            self._send_bytes(404, "text/plain", b"Not Found", False)
            return
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8", "replace")
        with self.state.lock:
            self.state.stats["browse_calls"] += 1

        root = ET.fromstring(body)
        obj_id = self._find_text(root, "ObjectID") or "0"
        start_idx = int(self._find_text(root, "StartingIndex") or "0")
        req_count = int(self._find_text(root, "RequestedCount") or "200")
        if req_count <= 0:
            req_count = 200

        dir_path = self.state.resolve_object_path(obj_id)
        if dir_path is None or not dir_path.is_dir():
            self._send_bytes(500, "text/xml", b"<error/>", False)
            return

        entries = sorted(dir_path.iterdir(), key=lambda p: p.name.lower())
        all_didl = []
        for entry in entries:
            if entry.name.startswith("."):
                continue
            rel = entry.relative_to(self.state.root_dir).as_posix()
            mtime_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(entry.stat().st_mtime))
            if entry.is_dir():
                thumb = find_sidecar_thumb(entry)
                art_xml = ""
                if thumb is not None:
                    t_rel = urllib.parse.quote(thumb.relative_to(self.state.root_dir).as_posix())
                    art_xml = f'<upnp:albumArtURI>{xml_escape(self.state.base_url() + "/thumb/" + t_rel)}</upnp:albumArtURI>'
                all_didl.append(
                    f'<container id="{xml_escape(urllib.parse.quote(rel))}" parentID="{xml_escape(obj_id)}" restricted="1">'
                    f'<dc:title>{xml_escape(entry.name)}</dc:title>'
                    f'<dc:date>{mtime_iso}</dc:date>'
                    f'<upnp:class>object.container.storageFolder</upnp:class>'
                    f'{art_xml}</container>'
                )
            elif entry.suffix.lower() in MEDIA_EXTS:
                size = entry.stat().st_size
                mime, _ = mimetypes.guess_type(entry.name)
                mime = mime or "video/x-matroska"
                media_url = self.state.base_url() + "/media/" + urllib.parse.quote(rel)
                thumb = find_sidecar_thumb(entry)
                thumb_xml = ""
                if thumb is not None:
                    t_url = self.state.base_url() + "/thumb/" + urllib.parse.quote(
                        thumb.relative_to(self.state.root_dir).as_posix()
                    )
                    thumb_xml = f'<upnp:albumArtURI dlna:profileID="JPEG_TN">{xml_escape(t_url)}</upnp:albumArtURI>'
                all_didl.append(
                    f'<item id="{xml_escape(urllib.parse.quote(rel))}" parentID="{xml_escape(obj_id)}" restricted="1">'
                    f'<dc:title>{xml_escape(entry.name)}</dc:title>'
                    f'<dc:date>{mtime_iso}</dc:date>'
                    f'<upnp:class>object.item.videoItem</upnp:class>'
                    f'{thumb_xml}'
                    f'<res size="{size}" protocolInfo="http-get:*:{mime}:*">{xml_escape(media_url)}</res>'
                    f'</item>'
                )

        # Intentionally cap page size at 2 items to exercise client SOAP pagination in E2E tests.
        page_cap = min(req_count, 2)
        page = all_didl[start_idx:start_idx + page_cap]
        didl = (
            '<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
            'xmlns:dc="http://purl.org/dc/elements/1.1/" '
            'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" '
            'xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/">'
            + "".join(page)
            + "</DIDL-Lite>"
        )
        soap = (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
            '<s:Body><u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">'
            f'<Result>{xml_escape(didl)}</Result>'
            f'<NumberReturned>{len(page)}</NumberReturned>'
            f'<TotalMatches>{len(all_didl)}</TotalMatches>'
            '<UpdateID>1</UpdateID>'
            '</u:BrowseResponse></s:Body></s:Envelope>'
        ).encode("utf-8")
        self._send_bytes(200, "text/xml; charset=utf-8", soap, False)

    def _serve_file_range(self, path: Path, head_only: bool):
        data = path.read_bytes()
        total = len(data)
        range_hdr = self.headers.get("Range")
        mime, _ = mimetypes.guess_type(path.name)
        mime = mime or "application/octet-stream"
        if range_hdr and range_hdr.lower().startswith("bytes="):
            spec = range_hdr[6:].split(",")[0].strip()
            s_str, _, e_str = spec.partition("-")
            if s_str == "":
                suffix = int(e_str)
                start = max(0, total - suffix)
                end = total - 1
            else:
                start = int(s_str)
                end = int(e_str) if e_str else total - 1
                end = min(end, total - 1)
            if start >= total or end < start:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{total}")
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()
                return
            chunk = data[start:end + 1]
            self.send_response(206)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Type", mime)
            self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
            self.send_header("Content-Length", str(len(chunk)))
            self.send_header("Connection", "close")
            self.end_headers()
            if not head_only:
                self.wfile.write(chunk)
        else:
            self.send_response(200)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(total))
            self.send_header("Connection", "close")
            self.end_headers()
            if not head_only:
                self.wfile.write(data)

    def _send_bytes(self, status: int, content_type: str, body: bytes, head_only: bool):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        if not head_only:
            self.wfile.write(body)

    def _inside_root(self, target: Path) -> bool:
        try:
            target.relative_to(self.state.root_dir)
            return True
        except ValueError:
            return False

    def _find_text(self, root: ET.Element, local_name: str) -> str | None:
        for el in root.iter():
            tag = el.tag.split("}", 1)[-1]
            if tag == local_name:
                return (el.text or "").strip()
        return None

    def _build_desc_xml(self) -> str:
        return (
            '<?xml version="1.0" encoding="utf-8"?>'
            '<root xmlns="urn:schemas-upnp-org:device-1-0">'
            '<specVersion><major>1</major><minor>0</minor></specVersion>'
            f'<URLBase>{xml_escape(self.state.base_url())}</URLBase>'
            '<device>'
            '<deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>'
            f'<friendlyName>{xml_escape(self.state.friendly_name)}</friendlyName>'
            '<manufacturer>mpv-android-sim</manufacturer>'
            f'<UDN>{xml_escape(self.state.udn)}</UDN>'
            '<iconList><icon><mimetype>image/jpeg</mimetype><width>48</width><height>48</height><depth>24</depth><url>/icon.jpg</url></icon></iconList>'
            '<serviceList><service>'
            '<serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>'
            '<serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>'
            '<SCPDURL>/scpd.xml</SCPDURL>'
            '<controlURL>/ctl/ContentDir</controlURL>'
            '<eventSubURL>/evt/ContentDir</eventSubURL>'
            '</service></serviceList>'
            '</device></root>'
        )


class ThreadingUpnpHttpServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def start_ssdp_responder(state: UpnpState, ssdp_host: str, ssdp_port: int, stop_event: threading.Event) -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
    except Exception:
        pass
    if ssdp_host.startswith("239."):
        sock.bind(("", ssdp_port))
        mreq = socket.inet_aton(ssdp_host) + socket.inet_aton(state.bind_ip)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
    else:
        sock.bind((ssdp_host, ssdp_port))
    bound_port = sock.getsockname()[1]
    sock.settimeout(0.2)

    def loop():
        loc = f"{state.base_url()}/desc.xml"
        while not stop_event.is_set():
            try:
                data, addr = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            text = data.decode("utf-8", "replace")
            if not text.startswith("M-SEARCH"):
                continue
            st = "urn:schemas-upnp-org:device:MediaServer:1"
            for line in text.splitlines():
                if line.lower().startswith("st:"):
                    st = line.split(":", 1)[1].strip()
            reply = (
                "HTTP/1.1 200 OK\r\n"
                "CACHE-CONTROL: max-age=1800\r\n"
                "EXT:\r\n"
                f"LOCATION: {loc}\r\n"
                "SERVER: Linux/6.1 UPnP/1.0 SimMediaServer/1.0\r\n"
                f"ST: {st}\r\n"
                f"USN: {state.udn}::{st}\r\n\r\n"
            ).encode("utf-8")
            sock.sendto(reply, addr)
        sock.close()

    threading.Thread(target=loop, daemon=True, name="sim-ssdp").start()
    return bound_port


def encode_nb_wildcard() -> bytes:
    raw = "*".ljust(16, "\x00").encode("ascii")
    out = bytearray([32])
    for b in raw:
        out.append(ord("A") + ((b >> 4) & 0x0F))
        out.append(ord("A") + (b & 0x0F))
    out.append(0)
    return bytes(out)


def start_netbios_responder(bind_ip: str, nb_port: int, server_name: str, stop_event: threading.Event) -> int:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((bind_ip, nb_port))
    bound_port = sock.getsockname()[1]
    sock.settimeout(0.2)
    nb_name = encode_nb_wildcard()
    ip_bytes = socket.inet_aton(bind_ip)

    def loop():
        while not stop_event.is_set():
            try:
                data, addr = sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            if len(data) < 12 + 34 + 4:
                continue
            tx_id = struct.unpack("!H", data[:2])[0]
            qtype = struct.unpack("!H", data[len(data) - 4:len(data) - 2])[0]
            if qtype == 0x0020:
                resp = (
                    struct.pack("!HHHHHH", tx_id, 0x8580, 0, 1, 0, 0)
                    + nb_name
                    + struct.pack("!HHIH", 0x0020, 0x0001, 300, 6)
                    + b"\x00\x00"
                    + ip_bytes
                )
                sock.sendto(resp, addr)
            elif qtype == 0x0021:
                padded_srv = server_name.upper()[:15].ljust(15).encode("ascii")
                padded_grp = b"WORKGROUP      "
                rec_srv = padded_srv + bytes([0x20]) + struct.pack("!H", 0x0400)
                rec_ws = padded_srv + bytes([0x00]) + struct.pack("!H", 0x0400)
                rec_grp = padded_grp + bytes([0x00]) + struct.pack("!H", 0x8400)
                rdata = bytes([3]) + rec_srv + rec_ws + rec_grp + bytes(46)
                resp = (
                    struct.pack("!HHHHHH", tx_id, 0x8400, 0, 1, 0, 0)
                    + nb_name
                    + struct.pack("!HHIH", 0x0021, 0x0001, 0, len(rdata))
                    + rdata
                )
                sock.sendto(resp, addr)
        sock.close()

    threading.Thread(target=loop, daemon=True, name="sim-netbios").start()
    return bound_port


def start_smb_server(
    bind_ip: str,
    smb_port: int,
    root_dir: Path,
    share_name: str,
    username: str,
    password: str,
    guest_only: bool,
) -> tuple[object, int]:
    from impacket import ntlm, smbserver

    if smb_port == 0:
        smb_port = pick_free_tcp_port(bind_ip)
    server = smbserver.SimpleSMBServer(listenAddress=bind_ip, listenPort=smb_port)
    server.setSMB2Support(True)
    server.addShare(share_name, str(root_dir), readOnly="no")
    server.addShare("HIDDEN$", str(root_dir), readOnly="yes")
    if not guest_only:
        lmhash = ntlm.compute_lmhash(password).hex()
        nthash = ntlm.compute_nthash(password).hex()
        server.addCredential(username, 1000, lmhash, nthash)

    t = threading.Thread(target=server.start, daemon=True, name="sim-smb")
    t.start()

    deadline = time.time() + 5.0
    while time.time() < deadline:
        try:
            with socket.create_connection((bind_ip, smb_port), timeout=0.2):
                break
        except OSError:
            time.sleep(0.05)
    return server, smb_port


def main() -> int:
    ap = argparse.ArgumentParser(description="Simulated UPnP and SMB2 servers for mpv-android testing")
    ap.add_argument("--mode", choices=("upnp", "smb", "both"), default="both")
    ap.add_argument("--bind-ip", default="127.0.0.1")
    ap.add_argument("--root-dir", default="")
    ap.add_argument("--upnp-name", default="Sim-UPnP-NAS")
    ap.add_argument("--upnp-http-port", type=int, default=0)
    ap.add_argument("--ssdp-host", default="127.0.0.1")
    ap.add_argument("--ssdp-port", type=int, default=0)
    ap.add_argument("--smb-name", default="SIMNAS")
    ap.add_argument("--smb-port", type=int, default=0)
    ap.add_argument("--netbios-port", type=int, default=0)
    ap.add_argument("--smb-share", default="Media")
    ap.add_argument("--smb-user", default="testuser")
    ap.add_argument("--smb-pass", default="testpass")
    ap.add_argument("--smb-guest", action="store_true")
    ap.add_argument("--ready-file", default="")
    args = ap.parse_args()

    temp_dir = None
    if args.root_dir:
        root_dir = Path(args.root_dir)
        if not root_dir.exists() or not any(root_dir.iterdir()):
            seed_media_tree(root_dir)
    else:
        temp_dir = tempfile.TemporaryDirectory(prefix="mpv-sim-")
        root_dir = Path(temp_dir.name)
        seed_media_tree(root_dir)

    stop_event = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop_event.set())
    signal.signal(signal.SIGINT, lambda *_: stop_event.set())

    info: dict = {"root_dir": str(root_dir)}
    http_server = None
    smb_srv = None

    if args.mode in ("upnp", "both"):
        state = UpnpState(root_dir, args.upnp_name, args.bind_ip)
        http_server = ThreadingUpnpHttpServer((args.bind_ip, args.upnp_http_port), UpnpHttpHandler)
        http_server.upnp_state = state
        state.http_port = http_server.server_address[1]
        threading.Thread(target=http_server.serve_forever, daemon=True, name="sim-upnp-http").start()
        bound_ssdp = start_ssdp_responder(state, args.ssdp_host, args.ssdp_port, stop_event)
        info["upnp"] = {
            "name": args.upnp_name,
            "host": args.bind_ip,
            "http_port": state.http_port,
            "ssdp_host": args.ssdp_host,
            "ssdp_port": bound_ssdp,
            "location_url": f"{state.base_url()}/desc.xml",
            "control_url": f"{state.base_url()}/ctl/ContentDir",
            "stats_url": f"{state.base_url()}/stats",
        }

    if args.mode in ("smb", "both"):
        smb_srv, bound_smb = start_smb_server(
            args.bind_ip,
            args.smb_port,
            root_dir,
            args.smb_share,
            args.smb_user,
            args.smb_pass,
            args.smb_guest,
        )
        bound_nb = start_netbios_responder(args.bind_ip, args.netbios_port, args.smb_name, stop_event)
        info["smb"] = {
            "name": args.smb_name,
            "host": args.bind_ip,
            "smb_port": bound_smb,
            "netbios_port": bound_nb,
            "share": args.smb_share,
            "username": args.smb_user,
            "password": args.smb_pass,
            "guest": args.smb_guest,
        }

    payload = json.dumps(info)
    if args.ready_file:
        Path(args.ready_file).write_text(payload)
    print(payload, flush=True)

    while not stop_event.is_set():
        stop_event.wait(0.3)

    if http_server is not None:
        http_server.shutdown()
        http_server.server_close()
    if smb_srv is not None:
        try:
            smb_srv.stop()
        except Exception:
            pass
    if temp_dir is not None:
        temp_dir.cleanup()
    return 0


if __name__ == "__main__":
    sys.exit(main())
