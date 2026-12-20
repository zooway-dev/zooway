"""Reject untranslated page responses and mail at their source, before packaging."""
import json
import sys
from bisect import bisect_right
from functools import lru_cache
from http import HTTPStatus
from pathlib import Path

from architecture_rules import lex

ROOT = Path(__file__).resolve().parents[1]
BUNDLES = ROOT / "common/src/main/resources/org/zooway/common/i18n"

# Wire input, not translated UI. Pin the exact text so edits and other strings are still checked.
WIRE_TEXT = {
    ("control/observability/traffic/model/TrafficWindow.kt", "HTTP $status"),  # HTTP status label
    ("control/observability/traffic/model/TrafficWindow.kt", "未知"),  # historical dimension key
    ("gateway/diagnostics/MediaProbeResult.kt", "开通"),  # provider response marker
    ("control/api/portal/billing/PaymentCallbacksController.kt", "success"),  # processor acknowledgements
    ("control/api/portal/billing/PaymentCallbacksController.kt", "fail"),
    ("control/alerts/AlertWebhookClient.kt", "[${row.severity}] ${row.summary}"),  # already rendered summary
    ("control/billing/wallet/WalletAdmissionManager.kt", "operator: "),  # audit prefix
    ("control/directory/scim/ScimDiscovery.kt", "Source credential"),  # SCIM service description
    ("protocol/diagnostics/NativeProbeFields.kt", "A connectivity test"),  # tool definition for the upstream
    ("protocol/media/MediaApiHandler.kt", "蓝色背景上一颗缓慢旋转的白色小球。"),  # probe prompt
}

# These operations use the same badInput/conflict wrappers for private RPC, admission or
# SCIM, outside PageValidation. This exception does not cover envelopes, UI fields or mail.
WIRE_VALIDATORS = {
    "BatchFileManifestService": {"save"}, "BatchFileRepo": {"register"},
    "BatchMeteringService": {"importItems"}, "BatchMeterManager": {"finish"},
    "MediaBatchManager": {"finish", "dispatchSync", "create", "itemRow"}, "MediaBatchService": {"claim"},
    "BatchManifestClient": {"withManifest", "read"}, "LeaseReturnManager": {"closeLocked"},
    "LeaseReturnService": {"heartbeat"}, "PrepaidLeaseReceiptManager": {"acceptPrepaidLeases"},
    "PrepaidLeaseService": {"leaseHolder", "acquire"}, "BillingEvidenceJournal": {"recordsInWindow"},
    "LedgerWeeks": {"prepaidLeaseWeek"}, "TokenWindowRepo": {"recordRealtimeRateRounds", "recordRateTokens"},
    "RealtimeRateClient": {"realtimeRateUnavailable"}, "RealtimeWalletManager": {"unused", "open", "arm"},
    "RealtimeWalletService": {"checkRounds"}, "WalletAdmissionService": {"batch"},
    "WalletAdmissionManager": {"checkBudget", "checkVideoRateBound", "reserve"},
    "WalletRepo": {"replayLease", "lockWallets", "writeEntries"}, "WalletTerms": {"forDisplay"},
    "CustomerConcurrencyManager": {"report"}, "CustomerConcurrencyService": {"report", "release", "validatePod", "acquire"},
    "CustomerLimitRepo": {"reusedOperation"}, "CustomerRateAllocator": {"callbackOrigin"},
    "CustomerRateManager": {"bindAddress"}, "CustomerRateService": {"actual"},
    "ScimAccess": {"reject"}, "DirectorySourceRepo": {"reserveScimObject"},
    "RuntimeNodesService": {"storeBatch", "prepare"}, "PrepaidMediaQuote": {"validateMediaLimits"},
    "ProviderConcurrencyService": {"validPod", "grant", "refresh", "requestId"},
    "ProviderGrantManager": {"issueOrReplay", "transact", "issue"},
    "RuntimeSlotManager": {"prepare", "acquire", "checkReceipts"}, "TaskConcurrencyDenied": {""},
    "TaskAdmissionRepo": {"acquireTaskConcurrency"}, "BatchResourceManager": {"save"},
    "TaskSubmissionManager": {"prepare"}, "TaskSubmissionService": {"result", "prepare", "remember"},
    "MediaMeterManager": {"complete"}, "MediaMeterService": {"complete"},
}
MESSAGES = {"message", "reason", "detail", "hint", "summary", "description", "explanation",
            "subject", "title", "advice", "suggestion", "warning", "resolution", "errorMessage",
            "label", "error", "msg", "recommendation", "tip", "instructions", "note", "caption",
            "actionLabel", "cause", "suggestions", "hints", "reasons", "issues", "warnings"}
VALIDATORS = {"badInput": "400", "conflict": "409", "forbidden": "403", "unauthorized": "401"}


@lru_cache(maxsize=None)
def bundle(name):
    lines = (BUNDLES / (name + "_en.properties")).read_text("utf-8").splitlines()
    return dict(line.split("=", 1) for line in lines if line and not line.startswith("#") and "=" in line)


def validations():
    # PageValidation maps by exact (status/business code, text), never by substring.
    return {(key.partition(".")[0], value) for key, value in bundle("validation").items()
            if not key.startswith(("field.", "batch.", "import."))}


def literal(token):
    if token.startswith('"""'):
        return token[3:-3]
    if not token.startswith('"'):
        return ""
    try:
        return json.loads(token)
    except ValueError:  # Kotlin permits \$ in an ordinary string.
        return token[1:-1]


def status_code(words, frame, call):
    if call in VALIDATORS:
        return VALIDATORS[call]
    # For ResponseStatusException the status immediately precedes the first comma.
    name = words[frame[2] - 2]
    if name == "UNPROCESSABLE_CONTENT":
        return "422"
    status = HTTPStatus.__members__.get(name)
    return str(status.value) if status else None


def human_text(value):
    # Wire IDs such as pending_submission and UPSTREAM_ERROR are not copy.
    return any(c.isascii() and c.isalpha() for c in value) and not (
        value.startswith(("/", "http:", "https:")) or
        (" " not in value and ("_" in value or value.startswith("$") or value.isupper())))


def findings(path, source, translated):
    """Use the architecture lexer for Kotlin/Java comments, quoted strings and nested blocks."""
    tokens = [(word, offset) for word, offset in lex(source) if not word.startswith(("//", "/*"))]
    words = [w for w, _ in tokens]
    lines = [i for i, c in enumerate(source) if c == "\n"]
    stem = Path(path).stem
    control = path.startswith("control/") and "/api/internal/" not in path
    pages = control or "/diagnostics/" in path or path == "common/http/PageResponse.kt"
    controller = path.startswith(("control/api/admin/", "control/api/portal/"))
    method = ""
    signature = False
    calls = []
    for i, (word, offset) in enumerate(tokens):
        if word == "fun":
            signature = True
        if word in ("(", "[", "{"):
            if signature and word == "(":
                method = words[i - 1]
                signature = False
            calls.append([i, i + 1])
        elif word == "," and calls:
            calls[-1].append(i + 1)
        elif word in (")", "]", "}") and calls:
            calls.pop()
        if not word.startswith('"'):
            continue
        value = literal(word)
        if not value or (path, value) in WIRE_TEXT:
            continue
        if any("\u3400" <= ch <= "\u9fff" for ch in value):
            yield bisect_right(lines, offset) + 1, "Chinese literal outside the UI bundles"
            continue

        frame = calls[-1] if calls else [0, 0]
        start, arg = frame[0], len(frame) - 2
        call = words[start - 1] if start else ""
        page_call = start >= 3 and words[start - 3:start - 1] == ["PageResponse", "."]
        before = [words[i-2] if i >= 2 else "", words[i-1] if i else ""]
        field = before[0].strip('"') if before[1] in ("to", "=") else ""
        if i >= 4 and words[i-3:i] == [":", "String", "="]:
            field = words[i-4]
        context = None
        if arg == 0 and (call in ("uiText", "validationMessage", "importMessage") or
                         call == "text" and start >= 3 and words[start-3] in ("language", "lang", "EN", "ZH_CN")):
            key = "import." + value if call == "importMessage" else value
            if "$" not in key and key not in bundle("validation" if call.endswith("Message") else "messages"):
                context = "unknown translation key"
        elif (call == "PageResponse" and arg in (1, 2)) or (page_call and arg == {"success": 0, "failure": 1}.get(call)):
            context = "page response"
        elif call == "sendMessage" and arg in (1, 2) and control:
            context = "mail subject/body"
        elif call == "ControlProblem" and arg == 3:
            codes = words[frame[2]:frame[3] - 1]
            if any((literal(token), value) in translated for token in codes):
                continue
            if codes == ["WalletReservation", ".", "BUSY"] and ("WALLET_ADMISSION_BUSY", value) in translated:
                continue
            if stem == "SlotAuthority" and value == "Slot authority expired or changed":
                continue
            context = "business error"
        elif pages and (call in VALIDATORS and arg == 0 or call == "ResponseStatusException" and arg == 1):
            if control and not controller and method in WIRE_VALIDATORS.get(stem, ()):
                continue
            if (status_code(words, frame, call), value) in translated:
                continue
            context = "untranslated validation"
        elif pages and human_text(value):
            if stem == "DirectoryHistoryManager" and ("directory", value) in translated:
                continue
            if path == "common/http/PageResponse.kt" and before == ["-", ">"]:
                context = "page fallback"
            elif call in ("put", "set", "of") and arg % 2 and literal(words[frame[arg]]) in MESSAGES:
                context = "response field"
            elif field in MESSAGES or (i >= 3 and before == ["+", "="] and words[i-3] in MESSAGES):
                context = "UI copy"
            elif call == "add" and start >= 3 and words[start-3] in MESSAGES:
                context = "UI list item"
            elif controller and (before[1] == "return" or call in ("body", "ok") or
                                 before == [")", "="] or (i >= 4 and words[i-4:i] == [")", ":", "String", "="])):
                context = "controller response"
            elif frame[-1] + 2 < i and words[frame[-1]].strip('"') in MESSAGES and (
                    words[frame[-1]+1] in ("to", "=") and before[-1] in ("else", ")", "+")):
                context = "conditional UI copy"
        if context:
            yield bisect_right(lines, offset) + 1, context


def main():
    translated = validations()
    count = failures = 0
    for module in ("common", "control", "protocol", "gateway"):
        for kind in ("kotlin", "java"):
            root = ROOT / module / "src/main" / kind / "org/zooway"
            if not root.exists():
                continue
            for file in sorted(root.rglob("*")):
                if file.suffix not in (".kt", ".java"):
                    continue
                count += 1
                for line, issue in findings(file.relative_to(root).as_posix(), file.read_text("utf-8"), translated):
                    print(f"{file.relative_to(ROOT).as_posix()}:{line}: {issue}. Use uiText, UiLanguage.text or validationMessage.")
                    failures += 1
    print(f"UI response checks: {count} source files, {failures} violations")
    return int(bool(failures) or not count)


if __name__ == "__main__":
    sys.exit(main())
