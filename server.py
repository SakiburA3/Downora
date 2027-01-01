"""TriSave server: serves the app and downloads videos with yt-dlp."""
import json, os, re, shutil, tempfile, threading, time, uuid
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit
import yt_dlp

ROOT = Path(__file__).resolve().parent
WORK = Path(tempfile.mkdtemp(prefix="trisave-"))
MAX_BYTES = 1024 ** 3          # 1 GB per file
MAX_ACTIVE = 2
TTL = 3600                     # finished files are deleted after an hour
HOSTS = ("facebook.com", "fb.watch", "youtube.com", "youtu.be", "instagram.com")
PUBLIC = re.compile(r"/(|index\.html|sw\.js|manifest\.webmanifest|icons/[\w-]+\.png)")
BASE = {"js_runtimes": {"deno": {}, "node": {}}, "quiet": True, "no_warnings": True, "noplaylist": True, "noprogress": True,
        "allowed_extractors": ["facebook.*", "youtube", "instagram.*"], "socket_timeout": 30}
jobs, lock = {}, threading.Lock()

class Cancelled(Exception):
    pass

def valid(url):
    p = urlsplit(url)
    h = (p.hostname or "").lower()
    return p.scheme in ("http", "https") and any(h == d or h.endswith("." + d) for d in HOSTS)

def options(quality, fmt):
    h = f"[height<={quality}]" if quality in ("1080", "720", "480", "360") else ""
    if fmt == "mp3":
        return {"format": "bestaudio/best",
                "postprocessors": [{"key": "FFmpegExtractAudio", "preferredcodec": "mp3"}]}
    if fmt == "webm":
        return {"format": f"bv*[ext=webm]{h}+ba[ext=webm]/b[ext=webm]{h}",
                "merge_output_format": "webm"}
    if fmt == "mp4":
        return {"format": f"bv*[ext=mp4]{h}+ba[ext=m4a]/b[ext=mp4]{h}/bv*{h}+ba/b{h}",
                "merge_output_format": "mp4"}
    return {"format": f"bv*{h}+ba/b{h}"}

def run(job, url, quality, fmt):
    def hook(d):
        if job["cancel"]:
            raise Cancelled()
        total = d.get("total_bytes") or d.get("total_bytes_estimate")
        done = d.get("downloaded_bytes", 0)
        if done > MAX_BYTES:
            raise ValueError("ফাইলটি ১ GB-এর বেশি")
        if total:
            job["progress"] = min(99, int(done * 100 / total))
    try:
        opts = {**BASE, **options(quality, fmt), "progress_hooks": [hook],
                "max_filesize": MAX_BYTES, "restrictfilenames": False,
                "outtmpl": str(job["dir"] / "%(title).80B [%(id)s].%(ext)s")}
        with yt_dlp.YoutubeDL(opts) as y:
            y.download([url])
        if job["cancel"]:
            raise Cancelled()
        files = [f for f in job["dir"].iterdir() if f.suffix not in (".part", ".ytdl")]
        if not files:
            raise ValueError("কোনো ফাইল পাওয়া যায়নি (সাইজ সীমা বা ফরম্যাট দেখুন)")
        job["file"] = max(files, key=lambda f: f.stat().st_size)
        job.update(progress=100, status="done")
    except Exception as e:
        job.update(status="cancelled" if job["cancel"] else "error",
                   error=re.sub(r"\x1b\[[0-9;]*m", "", str(e))[:250])
        shutil.rmtree(job["dir"], ignore_errors=True)
    job["ended"] = time.time()

def cleanup():
    for k, j in list(jobs.items()):
        if j.get("ended") and time.time() - j["ended"] > TTL:
            shutil.rmtree(j["dir"], ignore_errors=True)
            jobs.pop(k, None)

class Handler(SimpleHTTPRequestHandler):
    extensions_map = {**SimpleHTTPRequestHandler.extensions_map,
                      ".webmanifest": "application/manifest+json"}

    def __init__(self, *a, **k):
        super().__init__(*a, directory=str(ROOT), **k)

    def reply(self, code, data):
        body = json.dumps(data).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def job(self):
        m = re.fullmatch(r"/api/jobs/(\w+)(/file)?", urlsplit(self.path).path)
        return (jobs.get(m[1]), bool(m[2])) if m else (None, False)

    def do_GET(self):
        path = unquote(urlsplit(self.path).path)
        if path.startswith("/api/"):
            j, want_file = self.job()
            if not j:
                return self.reply(404, {"error": "কাজটি পাওয়া যায়নি"})
            if not want_file:
                return self.reply(200, {k: j.get(k) for k in ("status", "progress", "error")})
            if j["status"] != "done":
                return self.reply(409, {"error": "ফাইল প্রস্তুত নয়"})
            f = j["file"]
            self.send_response(200)
            self.send_header("Content-Type", self.guess_type(f.name))
            self.send_header("Content-Length", str(f.stat().st_size))
            self.send_header("X-Filename", quote(f.name))
            self.send_header("Content-Disposition", "attachment; filename*=UTF-8''" + quote(f.name))
            self.end_headers()
            with f.open("rb") as src:
                shutil.copyfileobj(src, self.wfile)
            return
        if not PUBLIC.fullmatch(path):
            return self.send_error(404)
        super().do_GET()

    def do_HEAD(self):
        self.send_error(405)

    def do_POST(self):
        # Requiring JSON stops other websites from posting to this server.
        if self.headers.get_content_type() != "application/json":
            return self.reply(415, {"error": "JSON দরকার"})
        try:
            size = int(self.headers.get("Content-Length", 0))
            if not 0 < size < 5000:
                raise ValueError
            data = json.loads(self.rfile.read(size))
            url = data["url"]
            if not valid(url):
                raise ValueError
        except Exception:
            return self.reply(400, {"error": "সমর্থিত লিংক দিন"})
        if self.path == "/api/info":
            try:
                with yt_dlp.YoutubeDL(BASE) as y:
                    i = y.extract_info(url, download=False)
                return self.reply(200, {k: i.get(k) for k in ("title", "thumbnail", "duration")})
            except Exception as e:
                return self.reply(502, {"error": str(e)[:250]})
        if self.path == "/api/jobs":
            with lock:
                cleanup()
                if sum(j["status"] == "running" for j in jobs.values()) >= MAX_ACTIVE:
                    return self.reply(429, {"error": "আরেকটি ডাউনলোড চলছে, একটু পরে চেষ্টা করুন"})
                jid = uuid.uuid4().hex
                d = WORK / jid
                d.mkdir()
                jobs[jid] = job = {"status": "running", "progress": 0, "cancel": False, "dir": d}
            threading.Thread(target=run, daemon=True,
                             args=(job, url, data.get("quality"), data.get("format"))).start()
            return self.reply(202, {"id": jid})
        self.reply(404, {"error": "নেই"})

    def do_DELETE(self):
        j, _ = self.job()
        if j:
            j["cancel"] = True
        self.reply(200, {"ok": True})

if __name__ == "__main__":
    host, port = os.environ.get("HOST", "127.0.0.1"), int(os.environ.get("PORT", 8000))
    print(f"TriSave: http://{host}:{port}")
    ThreadingHTTPServer((host, port), Handler).serve_forever()
