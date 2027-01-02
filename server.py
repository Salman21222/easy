import os
import json
import time
import base64
import secrets
import threading
from datetime import datetime, timedelta, timezone
from flask import Flask, request, jsonify
import requests

app = Flask(__name__)

BOT_TOKEN = os.environ.get("BOT_TOKEN", "").strip()
ADMIN_ID = os.environ.get("ADMIN_ID", "").strip()
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "").strip()
GITHUB_REPO = os.environ.get("GITHUB_REPO", "").strip()  # e.g. Salman21222/license-bot
GITHUB_BRANCH = os.environ.get("GITHUB_BRANCH", "main").strip()
KEYS_FILE = "keys.json"

lock = threading.Lock()
db = {"keys": {}}


def utc_now():
    return datetime.now(timezone.utc)


def github_load_keys():
    if not (GITHUB_TOKEN and GITHUB_REPO):
        return None
    url = f"https://api.github.com/repos/{GITHUB_REPO}/contents/{KEYS_FILE}?ref={GITHUB_BRANCH}"
    headers = {
        "Authorization": f"token {GITHUB_TOKEN}",
        "Accept": "application/vnd.github.v3+json",
    }
    try:
        r = requests.get(url, headers=headers, timeout=10)
        if r.status_code == 200:
            data = r.json()
            raw = base64.b64decode(data["content"]).decode("utf-8")
            return json.loads(raw)
    except Exception as e:
        print("GitHub load error:", e)
    return None


def github_save_keys(data_dict):
    if not (GITHUB_TOKEN and GITHUB_REPO):
        return
    url = f"https://api.github.com/repos/{GITHUB_REPO}/contents/{KEYS_FILE}"
    headers = {
        "Authorization": f"token {GITHUB_TOKEN}",
        "Accept": "application/vnd.github.v3+json",
    }
    sha = None
    try:
        r = requests.get(f"{url}?ref={GITHUB_BRANCH}", headers=headers, timeout=10)
        if r.status_code == 200:
            sha = r.json().get("sha")
    except Exception:
        pass

    content_b64 = base64.b64encode(
        (json.dumps(data_dict, indent=2) + "\n").encode("utf-8")
    ).decode("utf-8")
    payload = {
        "message": "Update keys.json",
        "content": content_b64,
        "branch": GITHUB_BRANCH,
    }
    if sha:
        payload["sha"] = sha
    try:
        requests.put(url, headers=headers, json=payload, timeout=10)
    except Exception as e:
        print("GitHub save error:", e)


def load_db():
    global db
    gh = github_load_keys()
    if gh and isinstance(gh, dict) and "keys" in gh:
        db = gh
        with open(KEYS_FILE, "w", encoding="utf-8") as f:
            json.dump(db, f, indent=2)
        return
    if os.path.exists(KEYS_FILE):
        try:
            with open(KEYS_FILE, "r", encoding="utf-8") as f:
                loaded = json.load(f)
                if isinstance(loaded, dict) and "keys" in loaded:
                    db = loaded
        except Exception:
            pass


def save_db():
    with open(KEYS_FILE, "w", encoding="utf-8") as f:
        json.dump(db, f, indent=2)
    threading.Thread(target=github_save_keys, args=(dict(db),), daemon=True).start()


def normalize_id(s):
    return "".join(ch for ch in (s or "").upper() if ch.isalnum())


def generate_key_code():
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    parts = ["".join(secrets.choice(alphabet) for _ in range(4)) for _ in range(3)]
    return "IGQC-" + "-".join(parts)


def parse_duration_days(token):
    t = (token or "").strip().lower()
    if t in ("life", "lifetime", "forever", "perm", "0"):
        return 0
    if t.endswith("d") and t[:-1].isdigit():
        return int(t[:-1])
    if t.isdigit():
        return int(t)
    return None


def create_keys(days, count=1):
    created = []
    with lock:
        for _ in range(count):
            k = generate_key_code()
            while k in db["keys"]:
                k = generate_key_code()
            db["keys"][k] = {
                "days": days,
                "expiry": "forever" if days == 0 else f"{days}d (starts on first use)",
                "device_id": "",
                "banned": False,
                "created_at": utc_now().strftime("%Y-%m-%d %H:%M UTC"),
            }
            created.append(k)
        save_db()
    return created


def format_duration_label(days):
    if days == 0:
        return "Lifetime"
    if days == 1:
        return "1 Day"
    return f"{days} Days"


# ---------------------------------------------------------
# Flask HTTP Endpoints
# ---------------------------------------------------------
@app.route("/", methods=["GET"])
def health():
    return jsonify({
        "status": "ok",
        "service": "IGQC License Server v2",
        "total_keys": len(db.get("keys", {})),
    })


@app.route("/verify", methods=["GET", "POST"])
def verify():
    if request.method == "POST":
        body = request.get_json(silent=True) or {}
        key_raw = body.get("key") or request.form.get("key") or ""
        dev_raw = body.get("device_id") or request.form.get("device_id") or ""
    else:
        key_raw = request.args.get("key", "")
        dev_raw = request.args.get("device_id", "")

    key = key_raw.strip().upper()
    dev_norm = normalize_id(dev_raw)

    if not key:
        return jsonify({
            "allowed": False,
            "status": "INVALID_KEY",
            "message": "Please enter a valid License Key.",
        })

    if not dev_norm:
        return jsonify({
            "allowed": False,
            "status": "INVALID_DEVICE",
            "message": "Device ID missing.",
        })

    newly_activated_info = None

    with lock:
        entry = db["keys"].get(key)
        if not entry:
            return jsonify({
                "allowed": False,
                "status": "INVALID_KEY",
                "message": "Invalid License Key. Contact Salman to get a valid key.",
            })

        if entry.get("banned", False):
            return jsonify({
                "allowed": False,
                "status": "BANNED",
                "message": "This License Key has been revoked by Admin.",
            })

        bound_dev = normalize_id(entry.get("device_id", ""))
        now = utc_now()

        # First-time activation: bind to this device & set expiry
        if not bound_dev:
            entry["device_id"] = dev_raw.strip().upper()
            entry["activated_at"] = now.strftime("%Y-%m-%d %H:%M UTC")
            days = int(entry.get("days", 0))
            if days > 0:
                exp_dt = now + timedelta(days=days)
                entry["expiry"] = exp_dt.strftime("%Y-%m-%d")
            else:
                entry["expiry"] = "forever"
            save_db()
            newly_activated_info = (key, entry["device_id"], entry["expiry"], entry["activated_at"])
        elif bound_dev != dev_norm:
            return jsonify({
                "allowed": False,
                "status": "DEVICE_MISMATCH",
                "message": "This key is already used on another phone. 1 Key = 1 Device.",
            })

        # Check expiry
        exp_str = (entry.get("expiry") or "forever").strip().lower()
        if exp_str not in ("forever", "lifetime", "unlimited", ""):
            try:
                exp_dt = datetime.strptime(exp_str, "%Y-%m-%d").replace(tzinfo=timezone.utc)
                end_of_day = exp_dt + timedelta(days=1) - timedelta(seconds=1)
                if now > end_of_day:
                    return jsonify({
                        "allowed": False,
                        "status": "EXPIRED",
                        "message": f"Your License Key expired on {exp_str}. Contact Salman to renew.",
                    })
            except Exception:
                pass

        expiry_out = entry.get("expiry", "forever")

    # Notify Admin on Telegram when a key is newly activated
    if newly_activated_info and ADMIN_ID:
        k, d_id, exp, act_time = newly_activated_info
        notify_text = (
            "🔔 <b>New License Activated!</b>\n"
            "━━━━━━━━━━━━━━━━━━\n"
            f"🔑 <b>Key:</b> <code>{k}</code>\n"
            f"📱 <b>Device ID:</b> <code>{d_id}</code>\n"
            f"📅 <b>Expiry:</b> {exp}\n"
            f"🕒 <b>Time:</b> {act_time}"
        )
        threading.Thread(target=tg_send, args=(ADMIN_ID, notify_text), daemon=True).start()

    return jsonify({
        "allowed": True,
        "status": "APPROVED",
        "message": "License Verified",
        "expiry": expiry_out,
    })


# ---------------------------------------------------------
# Telegram Admin Bot (Interactive Inline Buttons + Commands)
# ---------------------------------------------------------
def tg_api(method, payload=None, files=None):
    if not BOT_TOKEN:
        return None
    url = f"https://api.telegram.org/bot{BOT_TOKEN}/{method}"
    try:
        r = requests.post(url, data=payload, files=files, timeout=35)
        return r.json()
    except Exception:
        return None


def tg_send(chat_id, text, reply_markup=None):
    payload = {
        "chat_id": chat_id,
        "text": text,
        "parse_mode": "HTML",
    }
    if reply_markup:
        payload["reply_markup"] = json.dumps(reply_markup)
    return tg_api("sendMessage", payload)


def tg_answer_callback(callback_id, text=""):
    payload = {"callback_query_id": callback_id}
    if text:
        payload["text"] = text
    tg_api("answerCallbackQuery", payload)


def main_menu_keyboard():
    return {
        "inline_keyboard": [
            [
                {"text": "🔑 1 Day Key", "callback_data": "gen_1"},
                {"text": "🔑 7 Days Key", "callback_data": "gen_7"},
            ],
            [
                {"text": "🔑 30 Days Key", "callback_data": "gen_30"},
                {"text": "♾️ Lifetime Key", "callback_data": "gen_0"},
            ],
            [
                {"text": "📋 All Keys", "callback_data": "list"},
                {"text": "📊 Stats", "callback_data": "stats"},
            ],
            [
                {"text": "💾 Backup JSON", "callback_data": "backup"},
                {"text": "❓ Commands", "callback_data": "help"},
            ],
        ]
    }


def back_menu_keyboard(extra_row=None):
    rows = []
    if extra_row:
        rows.append(extra_row)
    rows.append([{"text": "🏠 Main Menu", "callback_data": "menu"}])
    return {"inline_keyboard": rows}


def get_stats_text():
    with lock:
        items = list(db["keys"].values())
    total = len(items)
    banned = sum(1 for v in items if v.get("banned"))
    bound = sum(1 for v in items if not v.get("banned") and v.get("device_id"))
    unused = total - banned - bound
    return (
        "📊 <b>IGQC License Stats</b>\n"
        "━━━━━━━━━━━━━━━━━━\n"
        f"📦 <b>Total Keys:</b> {total}\n"
        f"🔒 <b>Active (Bound):</b> {bound}\n"
        f"🟢 <b>Unused:</b> {unused}\n"
        f"🚫 <b>Banned:</b> {banned}"
    )


def send_main_menu(chat_id):
    text = (
        "🛡️ <b>IGQC License Manager</b>\n"
        "━━━━━━━━━━━━━━━━━━\n"
        "Nicher button e tap kore 1 click e key banao ba manage koro:"
    )
    tg_send(chat_id, text, reply_markup=main_menu_keyboard())


def send_generated_keys(chat_id, days, count=1):
    created = create_keys(days, count)
    label = format_duration_label(days)
    lines = "\n".join(f"<code>{k}</code>" for k in created)
    text = (
        f"✅ <b>Generated {len(created)} Key ({label})</b>\n"
        "━━━━━━━━━━━━━━━━━━\n"
        f"{lines}\n\n"
        "<i>(Key er upor tap korlei copy hobe)</i>"
    )
    extra = [
        {"text": f"➕ Another {label}", "callback_data": f"gen_{days}"},
        {"text": "📋 All Keys", "callback_data": "list"},
    ]
    tg_send(chat_id, text, reply_markup=back_menu_keyboard(extra))


def send_key_list(chat_id):
    with lock:
        items = list(db["keys"].items())
    if not items:
        tg_send(chat_id, "📭 Kono key banano hoy nai ekhono.", reply_markup=back_menu_keyboard())
        return
    lines = []
    for k, v in items[-25:]:
        if v.get("banned"):
            st = "🚫 BANNED"
        elif v.get("device_id"):
            st = f"🔒 BOUND ({v.get('expiry')})"
        else:
            st = f"🟢 UNUSED ({v.get('expiry')})"
        lines.append(f"<code>{k}</code>\n└ {st}")
    text = (
        f"📋 <b>Keys List (Showing {len(lines)} of {len(items)})</b>\n"
        "━━━━━━━━━━━━━━━━━━\n"
        + "\n".join(lines)
    )
    tg_send(chat_id, text, reply_markup=back_menu_keyboard())


def send_help(chat_id):
    text = (
        "❓ <b>Manual Commands</b>\n"
        "━━━━━━━━━━━━━━━━━━\n"
        "• <code>/menu</code> — Button Menu kholo\n"
        "• <code>/gen 1d</code> — 1 diner key\n"
        "• <code>/gen 7d 5</code> — 5 ta 7-diner key\n"
        "• <code>/gen 30d</code> — 30 diner key\n"
        "• <code>/gen lifetime</code> — Lifetime key\n"
        "• <code>/info KEY</code> — Key er Device ID & expiry\n"
        "• <code>/reset KEY</code> — Phone unbind koro\n"
        "• <code>/ban KEY</code> — Key block koro\n"
        "• <code>/backup</code> — keys.json download"
    )
    tg_send(chat_id, text, reply_markup=back_menu_keyboard())


def send_backup(chat_id):
    with lock:
        save_db()
    try:
        with open(KEYS_FILE, "rb") as f:
            tg_api("sendDocument", {"chat_id": chat_id}, files={"document": f})
    except Exception as e:
        tg_send(chat_id, f"❌ Backup error: {e}")


def handle_tg_callback(chat_id, user_id, callback_id, data):
    if ADMIN_ID and str(user_id) != ADMIN_ID:
        tg_answer_callback(callback_id, "Admin only!")
        return

    tg_answer_callback(callback_id)

    if data == "menu":
        send_main_menu(chat_id)
    elif data == "gen_1":
        send_generated_keys(chat_id, 1, 1)
    elif data == "gen_7":
        send_generated_keys(chat_id, 7, 1)
    elif data == "gen_30":
        send_generated_keys(chat_id, 30, 1)
    elif data == "gen_0":
        send_generated_keys(chat_id, 0, 1)
    elif data == "list":
        send_key_list(chat_id)
    elif data == "stats":
        tg_send(chat_id, get_stats_text(), reply_markup=back_menu_keyboard())
    elif data == "backup":
        send_backup(chat_id)
    elif data == "help":
        send_help(chat_id)


def handle_tg_command(chat_id, user_id, text):
    if ADMIN_ID and str(user_id) != ADMIN_ID:
        tg_send(chat_id, "⛔ Unauthorized. Admin only.")
        return

    parts = text.strip().split()
    cmd = parts[0].lower().split("@")[0]

    if cmd in ("/start", "/menu"):
        send_main_menu(chat_id)
        return

    if cmd == "/help":
        send_help(chat_id)
        return

    if cmd == "/stats":
        tg_send(chat_id, get_stats_text(), reply_markup=back_menu_keyboard())
        return

    if cmd == "/gen":
        dur_str = parts[1] if len(parts) >= 2 else "30d"
        count = int(parts[2]) if (len(parts) >= 3 and parts[2].isdigit()) else 1
        count = max(1, min(count, 25))
        days = parse_duration_days(dur_str)
        if days is None:
            tg_send(chat_id, "❌ Invalid duration.\nExample: <code>/gen 1d</code>, <code>/gen 30d</code>, <code>/gen lifetime</code>")
            return
        send_generated_keys(chat_id, days, count)
        return

    if cmd == "/list":
        send_key_list(chat_id)
        return

    if cmd == "/info" and len(parts) >= 2:
        k = parts[1].strip().upper()
        with lock:
            v = db["keys"].get(k)
        if not v:
            tg_send(chat_id, "❌ Key not found.", reply_markup=back_menu_keyboard())
            return
        status_icon = "🚫 BANNED" if v.get("banned") else ("🔒 BOUND" if v.get("device_id") else "🟢 UNUSED")
        tg_send(
            chat_id,
            f"🔍 <b>Key Details</b>\n"
            f"━━━━━━━━━━━━━━━━━━\n"
            f"🔑 <b>Key:</b> <code>{k}</code>\n"
            f"📌 <b>Status:</b> {status_icon}\n"
            f"📱 <b>Device:</b> <code>{v.get('device_id') or 'Not bound'}</code>\n"
            f"📅 <b>Expiry:</b> {v.get('expiry')}\n"
            f"🕒 <b>Created:</b> {v.get('created_at', '-')}\n"
            f"⚡ <b>Activated:</b> {v.get('activated_at', '-')}",
            reply_markup=back_menu_keyboard(),
        )
        return

    if cmd == "/reset" and len(parts) >= 2:
        k = parts[1].strip().upper()
        with lock:
            v = db["keys"].get(k)
            if not v:
                tg_send(chat_id, "❌ Key not found.")
                return
            v["device_id"] = ""
            save_db()
        tg_send(chat_id, f"♻️ Device unbound for <code>{k}</code>.\nEkhon notun phone e use kora jabe.", reply_markup=back_menu_keyboard())
        return

    if cmd == "/ban" and len(parts) >= 2:
        k = parts[1].strip().upper()
        with lock:
            v = db["keys"].get(k)
            if not v:
                tg_send(chat_id, "❌ Key not found.")
                return
            v["banned"] = True
            save_db()
        tg_send(chat_id, f"🚫 Key <code>{k}</code> has been BANNED.", reply_markup=back_menu_keyboard())
        return

    if cmd == "/backup":
        send_backup(chat_id)
        return


def bot_polling_loop():
    if not BOT_TOKEN:
        print("BOT_TOKEN not set; Telegram bot disabled.")
        return
    offset = 0
    while True:
        try:
            res = tg_api("getUpdates", {"timeout": 25, "offset": offset})
            if res and res.get("ok"):
                for upd in res.get("result", []):
                    offset = upd["update_id"] + 1
                    cb = upd.get("callback_query")
                    if cb:
                        cb_id = cb.get("id")
                        cb_data = cb.get("data") or ""
                        cb_user = (cb.get("from") or {}).get("id")
                        cb_chat = ((cb.get("message") or {}).get("chat") or {}).get("id")
                        if cb_chat and cb_id:
                            handle_tg_callback(cb_chat, cb_user, cb_id, cb_data)
                        continue

                    msg = upd.get("message") or {}
                    text = msg.get("text") or ""
                    chat_id = (msg.get("chat") or {}).get("id")
                    user_id = (msg.get("from") or {}).get("id")
                    if chat_id and text.startswith("/"):
                        handle_tg_command(chat_id, user_id, text)
        except Exception as e:
            print("Polling error:", e)
            time.sleep(3)


load_db()
threading.Thread(target=bot_polling_loop, daemon=True).start()

if __name__ == "__main__":
    port = int(os.environ.get("PORT", 10000))
    app.run(host="0.0.0.0", port=port)
