"""Welche YouTube-Clients kommen durch die Bot-Sperre? (nur Diagnose, läuft in GitHub Actions)"""
import json, os, re, ssl, sys, urllib.request, urllib.error

CLIENTS = json.load(open(os.path.join(os.path.dirname(__file__), "probe_clients.json")))
VIDEOS = ["dQw4w9WgXcQ", "jNQXAC9IVRw"]
LOCAL = os.environ.get("PROBE_LOCAL") == "1"   # im Claude-Container: www.youtube.com über Google-Aliase
ctx = ssl.create_default_context(cafile=os.environ.get("PROBE_CA")) if os.environ.get("PROBE_CA") else ssl.create_default_context()

def fix(url):
    if not LOCAL: return url
    return url.replace("https://www.youtube.com/youtubei/", "https://youtubei.googleapis.com/youtubei/").replace("https://www.youtube.com/", "https://youtube.googleapis.com/")

def http(url, data=None, headers=None, limit=None):
    req = urllib.request.Request(fix(url), data=data, headers=headers or {})
    try:
        with urllib.request.urlopen(req, context=ctx, timeout=25) as r:
            return r.status, r.read(limit) if limit else r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()[:500]
    except Exception as e:
        return -1, str(e).encode()

_sts = None
def sts():
    global _sts
    if _sts is None:
        _, js = http("https://www.youtube.com/iframe_api")
        h = re.search(rb"player\\?/([0-9a-f]{8})\\?/", js).group(1).decode()
        _, base = http(f"https://www.youtube.com/s/player/{h}/player_ias.vflset/en_US/base.js")
        _sts = int(re.search(rb"(?:signatureTimestamp|sts)\s*:\s*(\d{5})", base).group(1))
        print(f"Player {h}, sts {_sts}")
    return _sts

def probe(name, cfg, host, vid):
    client = dict(cfg["client"], hl="en", gl="US")
    ua = client.get("userAgent") or "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    h = {"Content-Type": "application/json", "User-Agent": ua, "X-YouTube-Client-Name": str(cfg["id"]),
         "X-YouTube-Client-Version": client["clientVersion"], "Origin": "https://www.youtube.com"}
    base = f"https://{host}/youtubei/v1/"
    st, v = http(base + "visitor_id?prettyPrint=false", json.dumps({"context": {"client": client}}).encode(), h)
    try:
        vd = json.loads(v)["responseContext"]["visitorData"]; client["visitorData"] = vd; h["X-Goog-Visitor-Id"] = vd
    except Exception:
        vd = None
    body = {"context": {"client": client, "request": {"useSsl": True}, "user": {"lockedSafetyMode": False}},
            "videoId": vid, "contentCheckOk": True, "racyCheckOk": True}
    if cfg["js"]:
        body["playbackContext"] = {"contentPlaybackContext": {"html5Preference": "HTML5_PREF_WANTS", "signatureTimestamp": sts()}}
    st, r = http(base + "player?prettyPrint=false", json.dumps(body).encode(), h)
    try:
        r = json.loads(r)
    except Exception:
        return f"HTTP {st} {r[:80]!r}"
    ps = r.get("playabilityStatus", {}); sd = r.get("streamingData", {})
    fmts = sd.get("adaptiveFormats", []) + sd.get("formats", [])
    direct = [f for f in fmts if "url" in f]; ciph = sum(1 for f in fmts if "signatureCipher" in f)
    fetch = ""
    if direct:
        u = direct[0]["url"]
        if "&n=" in u: fetch = "n-Parameter (JS nötig)"
        else:
            code, data = http(u + "&range=0-1023", b"x\0", {"User-Agent": ua}, limit=2048)
            fetch = f"Stream HTTP {code} {len(data)}B"
    return (f"{ps.get('status')} {(ps.get('reason') or '')[:60]!r} visitor={'j' if vd else 'n'} fmts={len(fmts)} "
            f"direkt={len(direct)} cipher={ciph} hls={'j' if sd.get('hlsManifestUrl') else 'n'} {fetch}")

import time
mode = os.environ.get("PROBE_MODE", "alle")
if mode == "reihenfolge":
    # Hängt die Sperre am Video oder an der Zahl der Anfragen? Erst das gesperrte Video, mit Pausen, dann andere
    seq = ["jNQXAC9IVRw", "dQw4w9WgXcQ", "9bZkp7q19f0", "WCZVH0EN50M", "aqz-KE-bpKQ", "kJQP7kiw5Fk", "jNQXAC9IVRw", "dQw4w9WgXcQ"]
    for i, vid in enumerate(seq):
        for name in ("visionos", "tv_samsung"):
            print(f"{time.strftime('%H:%M:%S')} {vid} {name:12} {probe(name, CLIENTS[name], 'youtubei.googleapis.com', vid)}", flush=True)
        time.sleep(20)
    sys.exit()
only = sys.argv[1:]
for vid in VIDEOS:
    print(f"=== {vid}")
    for name, cfg in CLIENTS.items():
        if only and name not in only: continue
        for host in ("www.youtube.com", "youtubei.googleapis.com"):
            if name.startswith("web_music") and host != "www.youtube.com": continue
            try:
                res = probe(name, cfg, "music.youtube.com" if name == "web_music" else host, vid)
            except Exception as e:
                res = f"Ausnahme {e!r}"[:200]
            print(f"{name:14} {host:24} {res}", flush=True)
