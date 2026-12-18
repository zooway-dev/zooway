"""Lexical checks for the production JVM sources. The packaged gate separately checks compiled references."""
import re
from bisect import bisect_right
from collections import Counter
from pathlib import PurePosixPath

from check_service_boundaries import sql_literal

# Kotlin and Java mix identifiers, escaped literals, backtick names and comments on a single line.
# Anchored alternatives consume disjoint characters; no nested ambiguous repetition. Whole files have
# no fixed size. Total matching cost is linear, including unterminated strings. A prefix trie cannot
# handle escapes or quoting, and a second hand-written scanner would duplicate those lexical states.
TOKEN = re.compile(r'//[^\n]*|/\*|"""|"(?:[^"\\\n]|\\.)*(?:"|(?=\n)|\Z)|'
                   r"'(?:[^'\\\n]|\\.)*(?:'|(?=\n)|\Z)|" r'`[^`\n]*`|[\w$]+|[^\s]')
SUFFIXES = ("MetricsQuery", "Controller", "Job", "Facade", "Service", "Client", "Manager", "Repo", "EsStore", "Query")
SIDE_READ = {"Query", "EsStore", "MetricsQuery"}
ALLOWED = {
    "Controller": {"Facade", "Service"} | SIDE_READ, "Job": {"Facade", "Service"} | SIDE_READ,
    "Facade": {"Service"} | SIDE_READ, "Service": {"Manager", "Repo", "Client"} | SIDE_READ,
    "Client": set(), "Manager": {"Repo"}, "Repo": set(), "Query": set(),
    "EsStore": {"Client"}, "MetricsQuery": {"Client"},
}
TRANSACTIONS = {"Transactional", "TransactionTemplate", "TransactionalOperator"}
JDBC = {"JdbcTemplate", "NamedParameterJdbcTemplate", "JdbcClient", "DataSource", "EntityManager",
        "Connection", "PreparedStatement", "DSLContext"}
NETWORK = {"WebClient", "RestClient", "RestTemplate", "HttpClient", "HttpURLConnection", "URLConnection",
           "LDAPConnection", "LDAPConnectionPool", "BCrypt", "BCryptPasswordEncoder", "Socket"}
FILE_IO = {"Files", "FileInputStream", "FileOutputStream", "RandomAccessFile"}
EXTERNAL = NETWORK | FILE_IO
WRITE = {"insert", "update", "delete", "merge", "truncate", "alter", "drop", "create"}
# Cross-domain writable CTE exceptions, when actually required, name (path, symbol, table)
# and document the atomic invariant in this file. Ordinary statements cannot use an exception.
ATOMIC_CTES = frozenset()
BLOCKING_IMPORTS = ("java.lang.Thread.sleep", "java.net.http.", "javax.naming.directory.", "com.unboundid.ldap.",
                    "org.springframework.security.crypto.bcrypt.", "org.springframework.web.reactive.function.client.",
                    "org.springframework.web.client.", "okhttp3.", "org.apache.hc.")
PUNCT = str.maketrans({c: " " + c + " " for c in "(),;="})


def lex(source):
    """Use find for multiline strings and nested comments so their braces never count as code."""
    i = 0
    while True:
        match = TOKEN.search(source, i)
        if not match:
            return
        value = match[0]
        start, i = match.span()
        if value == '"""':
            end = source.find(value, i)
            i = len(source) if end < 0 else end + 3
        elif value == "/*":
            depth = 1
            while depth:
                end = source.find("*/", i)
                nested = source.find("/*", i, end if end >= 0 else len(source))
                if nested >= 0:
                    depth += 1
                    i = nested + 2
                elif end >= 0:
                    depth -= 1
                    i = end + 2
                else:
                    i = len(source)
                    break
        yield source[start:i], start


def role(name):
    return next((suffix for suffix in SUFFIXES if name.endswith(suffix)), "")


def sql_access(literal, tables):
    """Extract operation targets (including writable CTEs); joins are permitted read dependencies."""
    words = literal.lower().translate(PUNCT).split()
    writes, reads, joins = set(), set(), set()
    for i, word in enumerate(words[:-1]):
        next_word = i+2 if words[i+1]=="only" and i+2<len(words) else i+1
        target = words[next_word].strip('"').removeprefix("public.")
        previous = words[i-1] if i else ""
        # In FOR NO KEY UPDATE OF <alias>, OF is not a write target. The read-only
        # gate checks the entire lock clause separately, including its alias form.
        if word == "update" and words[i-3:i] == ["for", "no", "key"]:
            continue
        if word == "into" and previous in {"insert", "merge"} or word == "update" and previous not in {"for","do"} and target != "set":
            writes.add(target)
        elif word == "from":
            (writes if previous == "delete" else reads).add(target)
        elif word == "join":
            joins.add(target)
        elif word in {"table", "truncate"} and (previous in WRITE or word == "truncate"):
            writes.add(target)
    # Kotlin interpolation and split literals leave the primary table unverifiable at compile time.
    # Keep these in the ownership check. CTE aliases, PG functions and derived tables are not business tables.
    dynamic_reads = {table for table in reads if "$" in table}
    if words and words[-1] == "from":
        dynamic_reads.add("<dynamic-from>")
    return writes, (reads & tables) | dynamic_reads, (reads | writes | joins) & tables


def checked_string(tokens, index):
    """Recognize local positive tests, early exits, and Kotlin's guarded takeIf chain."""
    words = [word for word,_ in tokens[max(0,index-48):index]]
    if len(words)<2 or words[-1]!=".":
        return False
    if words[-2]=="?" and words[-3:-2]==["}"]:
        # Only the predicate of the immediately preceding takeIf can guard its receiver.
        start = len(words)-4
        while start>=0 and words[start] not in {"{","}"}:
            start -= 1
        predicate = words[start+1:-3]
        if start>=1 and words[start-1:start+1]==["takeIf","{"]:
            return predicate[:3]==["it",".","isString"] and "|" not in predicate and "false" not in predicate
    receiver = words[-2]
    if not receiver.isidentifier():
        return False
    for j in range(len(words)-3,1,-1):
        if words[j] in {"fun","class","else",";"}:
            return False
        if words[j]!="isString":
            continue
        start = j-3 if words[j-2:j]==["?","."] else j-2
        if start<0 or words[start]!=receiver or words[j-1]!=".":
            continue
        tail = words[j+1:-2]
        negative = start>0 and words[start-1]=="!"
        if negative:
            return tail[:2]==["|","|"] or any(t in tail[:-1] for t in ("return","throw"))
        return not any(t in tail for t in ("}","|","false","throw")) and "return" not in tail[:-1]
    return False


def source_rules(path, source, owners, types):
    """Return identities with occurrence counts and source line for diagnostics."""
    path = str(path)
    prod = "/main/" in path
    control = prod and path.startswith("control/")
    reactive = prod and path.startswith(("gateway/", "protocol/"))
    service_type = role(PurePosixPath(path).stem)
    domain = path.partition("/control/")[-1] if "/control/" in path else ""
    repo = domain.removesuffix(".kt")
    maintenance = domain.startswith("maintenance/")
    tables = owners.keys()
    count, lines, used = Counter(), {}, set()
    offsets = [i for i,c in enumerate(source) if c == "\n"]
    raw_lines = source.splitlines()
    tokens = list(lex(source))
    depth = 0
    symbol = "<file>"
    class_symbol = "<file>"
    aliases = {}
    comments = []

    def flag(rule, detail, line):
        key = "|".join((symbol, rule, detail))
        count[key] += 1
        lines.setdefault(key, line + 1)

    def reason(line, names):
        return any(0 <= line - loc <= 3 and any(name in comment for name in names)
                   for loc, comment in comments[-6:])

    for index, (word, at) in enumerate(tokens):
        line = bisect_right(offsets, at)
        if word.startswith(("//", "/*")):
            comments.append((line+word.count("\n"), word.lower()))
            continue
        if word == "import":
            imported = raw_lines[line].split("//",1)[0].split()
            qualified = imported[1:2] if imported[1:2] != ["static"] else imported[2:3]
            target = qualified[0].rstrip(";") if qualified else ""
            if control and target.startswith(BLOCKING_IMPORTS) and service_type not in {"Client","EsStore","MetricsQuery"}:
                flag("external-import",target,line)
            if "as" in imported:
                aliases[imported[-1]] = target.rsplit(".",1)[-1]
        elif word in {"class", "interface", "object"} and index+1 < len(tokens):
            name = tokens[index+1][0]
            if name.isidentifier():
                symbol = class_symbol = name
        elif word == "fun":
            for j in range(index+1, min(index+40,len(tokens))):
                if tokens[j][0] == "(":
                    symbol = tokens[j-1][0].strip(chr(96))
                    break
        elif word == "}":
            depth = max(0, depth-1)
            if depth <= 1:
                symbol = class_symbol
        elif word == "{":
            depth += 1
            if depth >= 7 and not reason(line,("nesting", "嵌套")):
                flag("nesting", str(depth), line)
        elif word.startswith('"'):
            if control:
                literal = word.strip('"').strip()
                if sql_literal(literal) or literal.upper().startswith(("TRUNCATE ", "MERGE INTO ", "WITH RECURSIVE ")):
                    writes, reads, touched = sql_access(literal, tables)
                    used.update(touched)
                    meaningful = touched or {literal.split(None,1)[0].upper()}
                    if maintenance and literal.split(None,1)[0].upper() in {"ALTER","CREATE","DROP","LOCK","SET"}:
                        continue
                    if service_type == "Repo":
                        for table in writes | reads:
                            owner = owners.get(table,"")
                            allowed = owner == repo if table in writes else owner.rpartition("/")[0] == repo.rpartition("/")[0]
                            if not allowed and not (literal.lower().startswith("with ") and (path,symbol,table) in ATOMIC_CTES):
                                flag("repo-owner", table, line)
                    elif service_type in SIDE_READ:
                        for table in writes:
                            flag("read-only", table, line)
                        statement = " " + " ".join(literal.lower().translate(PUNCT).split()) + " "
                        if any(" for "+mode+" " in statement for mode in ("update","no key update","share","key share")):
                            flag("read-lock", ",".join(sorted(reads)) or "row", line)
                    else:
                        for table in meaningful:
                            flag("sql", table, line)
            continue
        elif word.isidentifier():
            resolved = aliases.get(word, word)
            nxt = tokens[index+1][0] if index+1 < len(tokens) else ""
            if resolved in {"Regex","Pattern","toRegex"} and (nxt == "(" or resolved == "Pattern" and nxt == "."):
                if not reason(line,("regex", "正则")):
                    flag("regex", resolved, line)
            if word == "stringValue" and nxt == "(":
                if not checked_string(tokens, index):
                    flag("jackson-string", tokens[index-2][0] if index>=2 else "receiver", line)
            if reactive and nxt == "(" and (word in {"block","blockFirst","blockLast","runBlocking"} or
                                           word=="sleep" and index>=2 and tokens[index-2][0]=="Thread"):
                flag("reactive-blocking", word, line)
            if control:
                target_role = role(resolved)
                if target_role and resolved in types and resolved != PurePosixPath(path).stem and service_type:
                    if target_role not in ALLOWED[service_type]:
                        flag("dependency", resolved, line)
                if not service_type and target_role == "Client" and resolved in types:
                    flag("external-io",resolved,line)
                if service_type in {"Controller","Job","Facade","Service","Client"} and resolved in TRANSACTIONS:
                    flag("orchestration-transaction",resolved,line)
                if resolved in JDBC and service_type not in {"Repo", "Query", "EsStore","MetricsQuery"} and not maintenance:
                    flag("jdbc", resolved, line)
                if resolved in EXTERNAL and service_type not in {"Client","EsStore","MetricsQuery"}:
                    flag("external-io", resolved, line)
                if word == "sleep" and index >= 2 and tokens[index-2][0]=="Thread" and service_type in {"Manager","Repo","Query",""}:
                    flag("external-io", "Thread.sleep", line)
    return count, lines, used
