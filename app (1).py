"""IntelliCare demo backend. Secrets stay on the server, never in the browser."""
import os
from flask import Flask, request, jsonify
from flask_cors import CORS
import requests
from dotenv import load_dotenv

load_dotenv()
app = Flask(__name__)
CORS(app, resources={r"/api/*": {"origins": os.getenv("ALLOWED_ORIGINS", "http://localhost:8000").split(",")}})

GEMINI_KEY = os.getenv("GEMINI_API_KEY", "")
HINDSIGHT_KEY = os.getenv("HINDSIGHT_API_KEY", "")
HINDSIGHT_URL = os.getenv("HINDSIGHT_BASE_URL", "https://api.hindsight.ai").rstrip("/")
DEFAULT_BANK = os.getenv("HINDSIGHT_BANK_ID", "intellicare-ai-3")
MODEL = os.getenv("GEMINI_MODEL", "gemini-2.5-flash")


def hs_headers():
    if not HINDSIGHT_KEY:
        raise RuntimeError("HINDSIGHT_API_KEY is not configured on the server")
    return {"Authorization": f"Bearer {HINDSIGHT_KEY}", "Content-Type": "application/json"}


@app.get("/api/health")
def health():
    return jsonify({"ok": True, "gemini_configured": bool(GEMINI_KEY), "hindsight_configured": bool(HINDSIGHT_KEY)})


@app.post("/api/memory/recall")
def memory_recall():
    data = request.get_json(force=True) or {}
    bank = data.get("bank_id") or DEFAULT_BANK
    try:
        r = requests.post(
            f"{HINDSIGHT_URL}/v1/default/banks/{bank}/memories/recall",
            headers=hs_headers(), json={"query": str(data.get("query", ""))[:2000], "budget": "mid", "max_tokens": 1024}, timeout=12)
        r.raise_for_status()
        payload = r.json()
        items = payload if isinstance(payload, list) else payload.get("results", payload.get("memories", []))
        memories = [x if isinstance(x, str) else (x.get("content") or x.get("text") or x.get("memory") or x.get("observation") or "") for x in items]
        return jsonify({"memories": [m for m in memories if m][:6]})
    except requests.RequestException as exc:
        return jsonify({"error": "Hindsight recall unavailable", "detail": str(exc)}), 502
    except RuntimeError as exc:
        return jsonify({"error": str(exc)}), 503


@app.post("/api/memory/retain")
def memory_retain():
    data = request.get_json(force=True) or {}
    bank = data.get("bank_id") or DEFAULT_BANK
    category = data.get("category")
    prompt = str(data.get("user_prompt", ""))[:4000]
    reply = str(data.get("assistant_reply", ""))[:6000]
    content = (f"[Category: {category}] " if category else "") + f"Customer: {prompt}\nSupport response: {reply}"
    tags = ["intellicare-3.0"] + ([str(category).lower().replace(" ", "-")] if category else [])
    try:
        r = requests.post(f"{HINDSIGHT_URL}/v1/default/banks/{bank}/memories", headers=hs_headers(), json={"items": [{"content": content, "tags": tags}]}, timeout=15)
        r.raise_for_status()
        return jsonify({"saved": True})
    except requests.RequestException as exc:
        return jsonify({"error": "Hindsight retain failed", "detail": str(exc)}), 502
    except RuntimeError as exc:
        return jsonify({"error": str(exc)}), 503


@app.post("/api/chat")
def chat():
    if not GEMINI_KEY:
        return jsonify({"error": "GEMINI_API_KEY is not configured on the server"}), 503
    data = request.get_json(force=True) or {}
    message = str(data.get("message", ""))[:4000]
    history = data.get("history", [])[-8:]
    memories = data.get("recalled_memories", [])[:6]
    category = data.get("category")
    memory_text = "\n".join(f"- {str(m)[:1000]}" for m in memories)
    system = (
        "You are IntelliCare, a careful electronics customer-support assistant. "
        "Reply in the user's language (English, Telugu, or Hindi). Ask clarifying questions when needed. "
        "Do not invent warranty, pricing, or product specifications. Clearly distinguish remembered customer context from verified facts. "
        "Use relevant prior Hindsight memories to personalize support.\n"
        f"Relevant Hindsight memories:\n{memory_text or '(No relevant memories found.)'}"
    )
    contents = []
    for item in history:
        role = "model" if item.get("role") == "assistant" else "user"
        text = str(item.get("content", ""))[:1000]
        if text:
            contents.append({"role": role, "parts": [{"text": text}]})
    contents.append({"role": "user", "parts": [{"text": (f"[Category: {category}] " if category else "") + message}]})
    try:
        r = requests.post(
            f"https://generativelanguage.googleapis.com/v1beta/models/{MODEL}:generateContent?key={GEMINI_KEY}",
            json={"systemInstruction": {"parts": [{"text": system}]}, "contents": contents,
                  "generationConfig": {"temperature": 0.4, "maxOutputTokens": 1000}}, timeout=30)
        r.raise_for_status()
        payload = r.json()
        answer = "".join(p.get("text", "") for p in payload.get("candidates", [{}])[0].get("content", {}).get("parts", []))
        if not answer.strip():
            return jsonify({"error": "The model returned an empty response"}), 502
        return jsonify({"response": answer})
    except requests.RequestException as exc:
        return jsonify({"error": "AI provider request failed", "detail": str(exc)}), 502


if __name__ == "__main__":
    app.run(host="127.0.0.1", port=int(os.getenv("PORT", "5000")), debug=False)
