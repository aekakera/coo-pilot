"""Check official GigaChat access and optionally exercise a read-only demo tool."""

import argparse
import asyncio
import getpass
import json
import os
import sys
from pathlib import Path

from dotenv import load_dotenv


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))

from drive_copilot.agent_provider import AgentProviderError, GigaChatProvider  # noqa: E402
from drive_copilot.agent_tools import TOOLS  # noqa: E402
from drive_copilot.gigachat import GigaChat, SCOPES, configured_credentials, configured_timeout  # noqa: E402
from drive_copilot.language import model_instructions  # noqa: E402


QUESTIONS = (
    ("ru", "Сколько я сегодня заработал в учебной смене?"),
    ("sah", "Күннээҕи дохуот туһунан ыйытыы. Сахалыы эппиэттээ."),
    ("ru+sah", "Күннээҕи дохуот? Проверь выручку в отчёте за сегодня и ответь сахалыы."),
)
TOOL_NAME = "get_financial_report"


async def exercise(provider):
    tool = TOOLS[TOOL_NAME].schema(TOOL_NAME)
    synthetic_report = json.dumps({"ok": True, "report": {"period": "day", "earnings": 542}})
    all_passed = True
    for label, question in QUESTIONS:
        instructions = model_instructions("ru" if label == "ru" else "sah")
        messages = [
            {"role": "system", "content": "Для вопроса о выручке используй get_financial_report с периодом day. "
                                          "После результата назови сумму." + instructions},
            {"role": "user", "content": question},
        ]
        try:
            first = await provider.complete(messages, [tool], stream=provider.supports_streaming)
            if len(first.calls) != 1 or first.calls[0].name != TOOL_NAME or first.calls[0].arguments != {"period": "day"}:
                print(f"{label}: expected tool call missing")
                all_passed = False
                continue
            messages.extend([first.assistant_message, {
                "role": "tool", "tool_call_id": first.calls[0].id, "content": synthetic_report,
            }])
            final = await provider.complete(messages, [tool], stream=provider.supports_streaming)
        except AgentProviderError as error:
            print(f"{label}: {error.code}")
            all_passed = False
            continue
        if not final.text or "542" not in final.text:
            print(f"{label}: tool called, response did not contain the demo amount")
            all_passed = False
            continue
        print(f"{label}: {TOOL_NAME}(day) → {' '.join(final.text.split())[:180]}")
    print(f"Reported tokens: {provider.usage_totals.total_tokens}")
    return all_passed


async def probe(args, key):
    try:
        timeout = configured_timeout()
        transport = GigaChat(scope=args.scope, timeout=timeout)
    except ValueError:
        print("GigaChat: unconfigured")
        return 2
    try:
        provider = GigaChatProvider(model=args.model, api_key=key, timeout=timeout, transport=transport)
        models = await provider.available_models()
        print("Models:", ", ".join(models) or "none")
        status = await provider.connection_status()
        if status["status"] != "ready":
            print(f"GigaChat: {status['code']}")
            return 1
        print(f"GigaChat: ready ({status['model']})")
        return 0 if not args.smoke or await exercise(provider) else 1
    except AgentProviderError as error:
        print(f"GigaChat: {error.code}")
        return 1
    finally:
        await transport.close()


def main():
    load_dotenv(ROOT / ".env")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scope", choices=SCOPES, help="Override GIGACHAT_SCOPE.")
    parser.add_argument("--model", default=os.getenv("GIGACHAT_MODEL", "").strip()
                        or os.getenv("AGENT_GIGACHAT_MODEL", "").strip(), help="Override GIGACHAT_MODEL or use auto.")
    parser.add_argument("--prompt", action="store_true", help="Read the authorization key without echoing it.")
    parser.add_argument("--smoke", action="store_true", help="Generate answers about one synthetic shift in three variants.")
    args = parser.parse_args()
    if args.prompt and not sys.stdin.isatty():
        parser.error("--prompt needs an interactive terminal")
    key = getpass.getpass("Authorization key: ").strip() if args.prompt else configured_credentials(agent=True)
    if not key:
        print("No authorization key is configured.")
        return 2
    return asyncio.run(probe(args, key))


if __name__ == "__main__":
    sys.exit(main())
