"""Prepare, inspect, detach or reattach one UTC ledger week using psql and the operator's PG connection."""
import argparse
from datetime import date, timedelta
from pathlib import Path
import os
import subprocess


PARENTS = ("billing_request", "billing_attempt", "billing_wallet_entry", "billing_prepaid_lease")
PARTS = ("request", "attempt", "entry", "lease")


def week_queries(start, end, children):
    path = (Path(__file__).resolve().parents[1] / "control/src/main/resources/org/zooway/control/ledger-week.queries")
    markers = dict(zip(PARTS, children))
    markers.update(week=f"DATE '{start}'", end=f"DATE '{end}'")
    result = {}
    for block in path.read_text(encoding="utf-8").split("-- @query ")[1:]:
        name, _, statement = block.partition("\n")
        for key, value in markers.items():
            statement = statement.replace(f"@{key}@", value)
        result[name.strip()] = statement.strip()
    return result


def period(value):
    start = date.fromisoformat(value)
    if value != start.isoformat() or start.weekday() != 0:
        raise ValueError("Expected an ISO Monday (YYYY-MM-DD)")
    return start, start + timedelta(days=7)


def billing_week_sql(action, value, timezone=None):
    start, end = period(value)
    children = [f"{parent}_w_{start:%Y%m%d}" for parent in PARENTS]
    week = f"DATE '{start}'"
    bounds = f"FOR VALUES FROM ('{start}') TO ('{end}')"
    marker = f"ledger_week={week} AND NOT deleted"
    header = ["BEGIN", "SET LOCAL lock_timeout = '1s'"]
    if timezone:
        # The week being detached is UTC. The active Key budget below follows the deployment's civil calendar.
        if not all(c.isascii() and (c.isalnum() or c in "/_+-") for c in timezone):
            raise ValueError("Expected a PostgreSQL time zone name")
        header.append(f"SET LOCAL TIME ZONE '{timezone}'")
    def reject(condition, detail):
        return f"DO $$ BEGIN IF {condition} THEN RAISE EXCEPTION '{value}: {detail}'; END IF; END $$"
    if action == "prepare":
        # Never recreate a detached child; restore must validate and attach the original rows.
        checked = f"(CHECK (ledger_week >= DATE '{start}' AND ledger_week < DATE '{end}'))"
        prepare = "; ".join(f"CREATE TABLE {child} PARTITION OF {parent} {checked} {bounds}"
                            + (" WITH (fillfactor=100)" if parent in ("billing_request", "billing_attempt") else "")
                            for parent,child in zip(PARENTS,children))
        header.append(f"""DO $$ BEGIN INSERT INTO billing_ledger_week(ledger_week) VALUES ({week}) ON CONFLICT DO NOTHING;
            IF FOUND THEN {prepare};
            ELSIF (SELECT archived FROM billing_ledger_week WHERE {marker})
                THEN RAISE EXCEPTION 'Archived week {value}: use restore'; END IF; END $$""")
    elif action == "status":
        header.append(f"SELECT ledger_week, archived, archived_counts FROM billing_ledger_week WHERE {marker}")
    elif action in ("archive", "restore"):
        close = action == "archive"
        queries = week_queries(start, end, children)
        header.append(queries["read_lock"])
        header.append(reject(f"NOT EXISTS(SELECT FROM billing_ledger_week WHERE {marker} AND archived={'false' if close else 'true'})",
                             "expected an attached week" if close else "expected a cold week"))
        # Lock only this week's rows against concurrent writes during the scan; new readers continue.
        header.append(queries["lock_rows"])
        counts = "ARRAY[" + ",".join(f"(SELECT count(*) FROM {child})" for child in children) + "]"
        if close:
            header.extend([
                queries["lock_adjustments"],
                f"""DO $$ DECLARE reason text; BEGIN
                    SELECT string_agg(detail, ', ') INTO reason FROM ({queries['blockers']}) blockers;
                    IF reason IS NOT NULL THEN RAISE EXCEPTION '{value}: %',reason; END IF; END $$""",
                queries["carry"], queries["mark_archived"],
            ])
        else:
            header.append(reject(f"{counts}<>(SELECT archived_counts FROM billing_ledger_week WHERE {marker})",
                                 "restored table row counts differ from the archive manifest"))
            header.append(f"UPDATE billing_archived_receivable SET deleted=true,last_update_time=statement_timestamp() WHERE {marker}")
            # Older offline backups may predate the lookup of late postings by their actual UTC day.
            request, attempt, entry, _ = children
            header.append(f"""UPDATE billing_ledger_week SET archived=false,history_extra_days=ARRAY(
                SELECT DISTINCT (t AT TIME ZONE 'UTC')::date AS d FROM (
                    SELECT first_seen_at AS t FROM {request} UNION ALL SELECT accepted_at FROM {request}
                    UNION ALL SELECT hold_created_at FROM {request} WHERE hold_state<>'none'
                    UNION ALL SELECT started_at FROM {attempt} UNION ALL SELECT create_time FROM {entry}
                ) times WHERE t<>TIMESTAMPTZ 'epoch' AND ((t AT TIME ZONE 'UTC')::date < {week}
                    OR (t AT TIME ZONE 'UTC')::date >= DATE '{end}') ORDER BY d
            ),last_update_time=statement_timestamp() WHERE {marker}""")
        # Acquire all parent locks without queuing behind live admissions. Failure rolls back the
        # entire carry and all DDL; the operator can retry. Only the metadata switch needs these locks.
        header.append(queries["lock_parents"])
        if close:
            header.extend(queries["detach_" + part] for part in PARTS)
        else:
            header.extend(f"ALTER TABLE {parent} ATTACH PARTITION {child} {bounds}" for parent,child in zip(PARENTS,children))
    else:
        raise ValueError(action)
    return ";\n".join([*header,"COMMIT"]) + ";\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action",choices=("prepare","status","archive","restore"))
    parser.add_argument("week",help="UTC Monday in YYYY-MM-DD format")
    parser.add_argument("--container",help="Run psql in this PostgreSQL container")
    parser.add_argument("--database",default=os.getenv("PGDATABASE","zooway"))
    parser.add_argument("--user",default=os.getenv("PGUSER","zooway"))
    parser.add_argument("--timezone",default=os.getenv("TZ"),help="Deployment time zone for current Key budgets; defaults to the PG session zone")
    args = parser.parse_args()
    cmd = ["docker","exec","-i",args.container] if args.container else []
    cmd += ["psql","-X","-v","ON_ERROR_STOP=1","-U",args.user,"-d",args.database]
    subprocess.run(cmd,input=billing_week_sql(args.action,args.week,args.timezone),text=True,check=True)
