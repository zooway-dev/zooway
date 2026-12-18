"""Check a running standalone monitoring stack using its real scrape target and provisioned dashboard."""
import base64
import json
import os
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen


def read(url, headers=None):
    with urlopen(Request(url, headers=headers or {}), timeout=10) as response:
        return json.load(response)


def main():
    prometheus = "http://127.0.0.1:" + os.environ.get("ZOOWAY_PROMETHEUS_PORT", "9090")
    grafana = "http://127.0.0.1:" + os.environ.get("ZOOWAY_GRAFANA_PORT", "3000")
    credential = ("admin:" + os.environ["ZOOWAY_GRAFANA_PASSWORD"]).encode()
    auth = {"Authorization": "Basic " + base64.b64encode(credential).decode()}
    target_list = prometheus + "/api/v1/targets?state=active"
    deadline = time.monotonic() + 90
    while True:
        targets = [t for t in read(target_list)["data"]["activeTargets"] if t["labels"]["job"] == "zooway"]
        if len(targets) == 1 and targets[0]["health"] == "up":
            break
        if time.monotonic() >= deadline:
            raise AssertionError([(t["scrapeUrl"], t["health"], t["lastError"]) for t in targets])
        time.sleep(2)
    assert targets[0]["scrapeUrl"].endswith("/internal/metrics"), targets[0]["scrapeUrl"]

    dashboard = read(grafana + "/api/dashboards/uid/zooway-runtime", auth)["dashboard"]
    datasource = read(grafana + "/api/datasources/uid/zooway-prom", auth)
    assert datasource["type"] == "prometheus" and datasource["isDefault"], datasource["name"]
    query_url = grafana + "/api/datasources/proxy/uid/zooway-prom/api/v1/query?"
    for name in ("gateway_active_sse", "protocol_active_sse", "control_provider_grants_granted_total", "model_ttft_seconds_count"):
        result = read(query_url + urlencode({"query": f'zooway_{name}{{job="zooway"}}'}), auth)
        assert len(result["data"]["result"]) == 1, name
    panels = dashboard["panels"]
    assert len(panels) == 8
    for panel in panels:
        assert panel["datasource"]["uid"] == datasource["uid"], panel["title"]
        for target in panel["targets"]:
            expr = target["expr"].replace("$__rate_interval", "5m")
            assert read(query_url + urlencode({"query": expr}), auth)["status"] == "success", expr
    print(f"Prometheus scraped one JVM. Grafana loaded {len(panels)} panels and executed their queries.")


if __name__ == "__main__":
    main()
