#!/usr/bin/env python3
"""One-time Tesla setup for Calm Car, run on the PC. Standard library only.

    tools/tesla.py doctor     go through the setup and say what is in place and what is missing; changes nothing
    tools/tesla.py check      test the client ID and secret, and say whether they alone can see the car
    tools/tesla.py key        make the key that signs commands, and print where its public half must be hosted
    tools/tesla.py host       put the public half online on a free Vercel site and note its domain;
                              'host <name>' picks the site's name, which the car shows when the key is approved
    tools/tesla.py register   register the domain with Tesla in every region (needs the public key hosted first)
    tools/tesla.py provision  hand the client ID, client secret and command key to the phone over adb
    tools/tesla.py login      sign in to Tesla in the PC's browser and hand the login to the phone
    tools/tesla.py pair       open the key-pairing link in the Tesla app on the phone
    tools/tesla.py push       hand over a login that 'login' could not deliver because the phone was not connected

Settings come from local.properties in the project root (gitignored):

    tesla.client_id=...
    tesla.client_secret=...
    tesla.domain=example.com                         where the public key is hosted, without https://; 'host' fills it in
    tesla.redirect=http://localhost:8765/callback    exactly as registered with Tesla
    tesla.region=na                                  or eu

"""
import http.server
import json
import os
import pathlib
import secrets
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
KEY = ROOT / "command-key.pem"
PUBLIC = ROOT / "com.tesla.3p.public-key.pem"
TOKEN = ROOT / "token.json"
SITE = ROOT / "site"
AUTH = "https://fleet-auth.prd.vn.cloud.tesla.com/oauth2/v3/token"
AUTHORIZE = "https://auth.tesla.com/oauth2/v3/authorize"
BASES = {"na": "https://fleet-api.prd.na.vn.cloud.tesla.com", "eu": "https://fleet-api.prd.eu.vn.cloud.tesla.com"}
SCOPES = "openid offline_access vehicle_device_data vehicle_location vehicle_cmds vehicle_charging_cmds"
PACKAGE = "com.kongeskog.car"
WELL_KNOWN = "/.well-known/appspecific/com.tesla.3p.public-key.pem"


def settings():
    path = ROOT / "local.properties"
    values = {}
    if path.exists():
        for line in path.read_text().splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                k, v = line.split("=", 1)
                values[k.strip()] = v.strip()
    return values


def need(values, *names):
    missing = [n for n in names if not values.get(n)]
    if missing:
        sys.exit("Missing from local.properties: " + ", ".join(missing))
    return [values[n] for n in names]


def base(values):
    return BASES.get(values.get("tesla.region", "na").lower(), BASES["na"])


def call(method, url, token=None, form=None, body=None):
    headers = {"Content-Type": "application/json"}
    data = None
    if form is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded"
        data = urllib.parse.urlencode(form).encode()
    elif body is not None:
        data = json.dumps(body).encode()
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=30) as reply:
            return json.loads(reply.read() or b"{}")
    except urllib.error.HTTPError as e:
        sys.exit(f"Tesla answered {e.code} to {method} {urllib.parse.urlsplit(url).path}:\n{e.read().decode(errors='replace')[:600]}")


def cmd_key(_):
    if KEY.exists():
        print(f"{KEY.name} already exists; keeping it.")
    else:
        # PKCS#8, which is what the app's build reads.
        subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", str(KEY)], check=True)
        KEY.chmod(0o600)
        print(f"Made {KEY.name}. It is the only copy: losing it means pairing a new key with the car.")
    subprocess.run(["openssl", "pkey", "-in", str(KEY), "-pubout", "-out", str(PUBLIC)], check=True)
    print(f"Public half written to {PUBLIC.name}. 'tools/tesla.py host' puts it online, or host it yourself at:")
    print(f"  https://<your domain>{WELL_KNOWN}")


def hosted(domain):
    """Whether this project's public key is what the domain serves."""
    try:
        with urllib.request.urlopen(f"https://{domain}{WELL_KNOWN}", timeout=20) as reply:
            return reply.read().decode().split() == PUBLIC.read_text().split()
    except Exception:
        return False


def set_property(name, value):
    """Sets one line of local.properties, keeping the rest of the file as it is."""
    path = ROOT / "local.properties"
    lines = path.read_text().splitlines() if path.exists() else []
    for i, line in enumerate(lines):
        if line.split("=", 1)[0].strip() == name:
            lines[i] = f"{name}={value}"
            break
    else:
        lines.append(f"{name}={value}")
    path.write_text("\n".join(lines) + "\n")


def cmd_host(values, name=None):
    """Publishes the public key on a free Vercel site and records its domain, so no website has to be set up by hand."""
    if not PUBLIC.exists():
        sys.exit("Run 'tools/tesla.py key' first.")
    domain = values.get("tesla.domain")
    if domain and name is None and hosted(domain):
        print(f"Already hosted at https://{domain}{WELL_KNOWN}")
        return
    vercel = shutil.which("vercel")
    if vercel is None:
        sys.exit("This needs the Vercel CLI and a free Vercel account:\n  npm install -g vercel\n  vercel login")
    link = SITE / ".vercel" / "project.json"
    if name is None:
        # The car's approval screen shows this name. A redeploy keeps the one the site already has.
        name = json.loads(link.read_text()).get("projectName") if link.exists() else "car-key-" + secrets.token_hex(3)
    folder = SITE / ".well-known" / "appspecific"
    folder.mkdir(parents=True, exist_ok=True)
    (folder / PUBLIC.name).write_text(PUBLIC.read_text())
    (SITE / "index.html").write_text("<!doctype html>\n<meta charset=\"utf-8\">\n<title>Key</title>\n<p>This site hosts the public key of a personal app.</p>\n")
    (SITE / "vercel.json").write_text(json.dumps({"headers": [{
        "source": "/.well-known/appspecific/(.*)", "headers": [{"key": "Content-Type", "value": "application/x-pem-file"}],
    }]}, indent=2) + "\n")
    command = [vercel, "deploy", "--prod", "--yes", "--name", name]
    if os.environ.get("VERCEL_SCOPE"):
        command += ["--scope", os.environ["VERCEL_SCOPE"]]
    print(f"Publishing to Vercel as '{name}'...")
    done = subprocess.run(command, cwd=SITE, capture_output=True, text=True)
    if done.returncode != 0:
        sys.exit("Vercel could not publish the site:\n" + (done.stderr or done.stdout)[-800:])
    domain = f"{name}.vercel.app"
    if not hosted(domain):
        sys.exit(f"Published, but https://{domain} does not serve the key. The name is probably taken:\n"
                 "run 'tools/tesla.py host <another-name>'.")
    set_property("tesla.domain", domain)
    print(f"The key is online at https://{domain}{WELL_KNOWN}")
    print(f"Now set the Allowed origin URL of your Tesla developer app to https://{domain}")
    print("and run 'tools/tesla.py register'.")


def partner_token(values, audience=None):
    client_id, secret = need(values, "tesla.client_id", "tesla.client_secret")
    reply = call("POST", AUTH, form={
        "grant_type": "client_credentials", "client_id": client_id, "client_secret": secret,
        "scope": SCOPES, "audience": audience or base(values),
    })
    return reply["access_token"]


def cmd_register(values):
    (domain,) = need(values, "tesla.domain")
    if not PUBLIC.exists():
        sys.exit("Run 'tools/tesla.py key' first.")
    url = f"https://{domain}{WELL_KNOWN}"
    if not hosted(domain):
        sys.exit(f"{url} does not serve this project's public key. Run 'tools/tesla.py host', or host it there yourself.")
    # Tesla asks for registration in every region, so the app keeps working for a car that is out of region.
    for region, api in BASES.items():
        token = partner_token(values, api)
        call("POST", api + "/api/1/partner_accounts", token=token, body={"domain": domain})
        seen = call("GET", api + "/api/1/partner_accounts/public_key?domain=" + urllib.parse.quote(domain), token=token)
        print(f"Registered {domain} in {region}. Tesla holds public key {seen.get('response', {}).get('public_key', '?')[:20]}...")


def open_in_browser(url):
    """The Windows browser when run from WSL, otherwise whatever opens URLs here."""
    for command in (["powershell.exe", "-NoProfile", "-Command", "Start-Process", f"'{url}'"], ["xdg-open", url]):
        try:
            subprocess.run(command, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return
        except Exception:
            continue


def wait_for_redirect(redirect):
    """Listens on the redirect's own port and returns the address Tesla sent the browser to."""
    parts = urllib.parse.urlsplit(redirect)
    seen = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if urllib.parse.urlsplit(self.path).path != parts.path:
                self.send_error(404)
                return
            seen["url"] = self.path
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write(b"Signed in. You can close this tab.")

        def log_message(self, *_):
            pass

    server = http.server.HTTPServer(("0.0.0.0" if parts.hostname != "127.0.0.1" else "127.0.0.1", parts.port or 80), Handler)
    server.timeout = 300
    print("Waiting for the browser. If it ends on an error page instead, press Ctrl+C and paste the address.")
    try:
        while "url" not in seen:
            server.handle_request()
    except KeyboardInterrupt:
        return None
    finally:
        server.server_close()
    return seen["url"]


def adb(*args, stdin=None):
    # Under WSL the phone is only visible to Windows' adb.
    tool = shutil.which("adb.exe") or shutil.which("adb") or sys.exit("adb is not installed.")
    return subprocess.run([tool, *args], input=stdin, capture_output=True)


def phone():
    """The serial of the Kompakt, so nothing is sent to another connected device."""
    listing = adb("devices", "-l").stdout.decode().replace("\r", "")
    for line in listing.splitlines()[1:]:
        fields = line.split()
        if len(fields) > 1 and fields[1] == "device" and "model:Kompakt" in fields:
            return fields[0]
    return None


def deliver(name, content):
    """Leaves a file where only adb and the app can reach it. The app takes it in and deletes it when next opened."""
    serial = phone()
    if serial is None:
        return "No Kompakt on adb."
    folder = f"/sdcard/Android/data/{PACKAGE}/files"
    done = adb("-s", serial, "shell", f"mkdir -p {folder} && cat > {folder}/{name}", stdin=content)
    return None if done.returncode == 0 else f"Could not write to the phone: {done.stderr.decode().strip()}"


def cmd_provision(values):
    """Hands the phone its credentials and command key, which it then stores encrypted. Nothing is built into the app."""
    client_id, secret = need(values, "tesla.client_id", "tesla.client_secret")
    if not KEY.exists():
        sys.exit("Run 'tools/tesla.py key' first.")
    body = "".join(line.strip() for line in KEY.read_text().splitlines() if not line.startswith("-----"))
    problem = deliver("setup.json", json.dumps({"client_id": client_id, "client_secret": secret, "command_key": body}).encode())
    if problem:
        sys.exit(problem)
    print("Credentials and command key handed to the phone. Open Car on the phone to take them in.")


def push_token():
    problem = deliver("token.json", TOKEN.read_bytes())
    if problem:
        print(f"{problem}\nThe login is still in {TOKEN.name}; run 'tools/tesla.py push' with the phone connected.")
        return
    # The app swaps this login for a new one on first use, which makes the copy here worthless.
    TOKEN.unlink()
    print("Login handed to the phone. Open Car on the phone to take it in.")


def cmd_push(_):
    if not TOKEN.exists():
        sys.exit("No saved login. Run 'tools/tesla.py login'.")
    push_token()


def cmd_login(values):
    client_id, secret, redirect = need(values, "tesla.client_id", "tesla.client_secret", "tesla.redirect")
    state = secrets.token_urlsafe(16)
    url = AUTHORIZE + "?" + urllib.parse.urlencode({
        "response_type": "code", "client_id": client_id, "redirect_uri": redirect, "scope": SCOPES,
        "state": state, "prompt_missing_scopes": "true", "show_keypair_step": "true",
    })
    print("Opening Tesla's sign-in page. If no browser opens, go to:\n\n  " + url + "\n")
    open_in_browser(url)
    local = urllib.parse.urlsplit(redirect).hostname in ("localhost", "127.0.0.1")
    landed = wait_for_redirect(redirect) if local else None
    if landed is None:
        landed = input("Paste the full address the browser ended on: ").strip()
    query = urllib.parse.parse_qs(urllib.parse.urlsplit(landed).query)
    if query.get("state", [""])[0] != state:
        sys.exit("That address does not belong to this sign-in. Run login again.")
    if "code" not in query:
        sys.exit("Tesla did not grant access: " + query.get("error_description", query.get("error", ["no code"]))[0])
    reply = call("POST", AUTH, form={
        "grant_type": "authorization_code", "client_id": client_id, "client_secret": secret,
        "code": query["code"][0], "audience": base(values), "redirect_uri": redirect,
    })
    if not reply.get("refresh_token"):
        sys.exit("Tesla gave no refresh token; the app needs the offline_access scope.")
    TOKEN.write_text(json.dumps({"refresh_token": reply["refresh_token"]}))
    TOKEN.chmod(0o600)
    push_token()


def cmd_pair(values):
    (domain,) = need(values, "tesla.domain")
    link = f"https://tesla.com/_ak/{domain}"
    serial = phone()
    if serial is None:
        sys.exit(f"No Kompakt on adb. Open this link on a phone with the Tesla app, near the car:\n  {link}")
    adb("-s", serial, "shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", link, "com.teslamotors.tesla")
    print("The Tesla app on the phone should now ask to add the key. Approve it with the car in reach.")


def cmd_check(values):
    """Whether the app's own (machine-to-machine) token can see a car, which decides if 'login' is needed."""
    token = partner_token(values)
    cars = call("GET", base(values) + "/api/1/vehicles", token=token).get("response") or []
    if not cars:
        print("Tesla accepted the client ID and secret, but that token sees no car.")
        print("Reading and commanding a car then needs an owner sign-in: 'tools/tesla.py login'.")
        return
    for car in cars:
        print(f"Sees a car: state {car.get('state')}, access {car.get('access_type')}")
    vins = [car["vin"] for car in cars]
    status = call("POST", base(values) + "/api/1/vehicles/fleet_status", token=token, body={"vins": vins}).get("response", {})
    print("Command key paired:", "yes" if status.get("key_paired_vins") else "no")


def public_hex():
    """This project's public key as Tesla prints it: the uncompressed point in hex."""
    der = subprocess.run(["openssl", "pkey", "-in", str(KEY), "-pubout", "-outform", "DER"], capture_output=True, check=True).stdout
    return der[-65:].hex()


def cmd_doctor(values):
    """Goes through the setup step by step and says what is in place. Reads only; changes nothing."""
    def line(ok, text, hint=""):
        print(("  ok   " if ok else "  --   ") + text + (f"\n         {hint}" if hint and not ok else ""))
        return ok

    print("On this computer")
    creds = line(bool(values.get("tesla.client_id") and values.get("tesla.client_secret")),
                 "client ID and secret in local.properties", "From your app on developer.tesla.com.")
    key = line(KEY.exists(), f"{KEY.name}", "Run 'tools/tesla.py key'.")
    if key:
        fresh = subprocess.run(["openssl", "pkey", "-in", str(KEY), "-pubout"], capture_output=True, text=True).stdout
        line(PUBLIC.exists() and PUBLIC.read_text().split() == fresh.split(), f"{PUBLIC.name} belongs to that key", "Run 'tools/tesla.py key'.")
    domain = values.get("tesla.domain", "")
    print("Online")
    online = line(bool(domain) and key and hosted(domain), f"public key served at {domain or '(no tesla.domain)'}", "Run 'tools/tesla.py host'.")
    if creds:
        try:
            token = partner_token(values)
        except SystemExit as e:
            token = None
            line(False, "Tesla accepts the client ID and secret", str(e).splitlines()[0])
        if token:
            line(True, "Tesla accepts the client ID and secret")
            if online:
                url = base(values) + "/api/1/partner_accounts/public_key?domain=" + urllib.parse.quote(domain)
                try:
                    seen = call("GET", url, token=token).get("response", {}).get("public_key", "")
                except SystemExit:
                    seen = ""
                line(seen.lower() == public_hex(), "domain registered with Tesla, with this key",
                     "Set the app's Allowed origin URL to the domain, then run 'tools/tesla.py register'.")
    print("On the phone")
    serial = phone()
    if line(serial is not None, "Kompakt connected over adb", "Connect it and allow USB debugging."):
        packages = adb("-s", serial, "shell", "pm", "list", "packages", PACKAGE).stdout.decode()
        line(f"package:{PACKAGE}" in packages, "app installed", "Install the APK from the latest release.")
        print("  The app's own Tesla account page (the gear) shows the rest: sign-in and the key on the car.")


COMMANDS = {"doctor": cmd_doctor, "check": cmd_check, "provision": cmd_provision, "key": cmd_key, "host": cmd_host, "register": cmd_register, "login": cmd_login, "push": cmd_push, "pair": cmd_pair}

if __name__ == "__main__":
    args = sys.argv[1:]
    if not args or args[0] not in COMMANDS or len(args) > (2 if args[0] == "host" else 1):
        sys.exit(__doc__)
    COMMANDS[args[0]](settings(), *args[1:])
