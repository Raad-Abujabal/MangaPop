"""Compare release builds on one disposable emulator. Never target a USB phone."""
import json
import math
import os
import re
import statistics
import subprocess
from collections import defaultdict
from pathlib import Path

REPORT_DIR = Path(os.environ.get("MP_BENCH_REPORT_DIR", "benchmark-results"))


def adb(*args):
    return subprocess.check_output(["adb", "-e", *args], text=True).strip()


def measure(tag, package, samples, payloads, accuracy):
    marker = "start-" + tag
    adb("shell", "log", "-t", "MPCompare", marker)
    tests = "com.raad.mangatranslator."
    result = adb("shell", "am", "instrument", "-w", "-e", "class",
                 tests + "PhaseTwoBenchTest," + tests + "DeviceBenchTest#bundledOcr",
                 package + ".test/androidx.test.runner.AndroidJUnitRunner")
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    (REPORT_DIR / (tag + "-instrumentation.txt")).write_text(result + "\n")
    log = adb("logcat", "-d", "-s", "MPCompare:I", "MPDevice:I", "MangaPopPerf:I")
    (REPORT_DIR / (tag + "-timings.log")).write_text(log.rsplit(marker, 1)[-1])
    if "OK (4 tests)" not in result:
        raise RuntimeError(result[-1400:])
    if marker not in log:
        raise ValueError("Missing benchmark boundary")
    lines = log.rsplit(marker, 1)[1].splitlines()
    timings = defaultdict(list)
    exact = defaultdict(list)
    digests = defaultdict(set)
    prep = []
    for line in lines:
        fields = dict(re.findall(r"(\w+)=([-\w]+)", line))
        if "MPDevice" in line and "totalUs" in fields:
            key = fields["mode"] + " " + fields["count"]
            for metric in ("firstUs", "totalUs", "replayUs"):
                timings[key + " " + metric].append(int(fields[metric]))
        elif "MPDevice" in line and "sha" in fields:
            key = fields["rows"]
            digests[key].add((fields["sha"], fields["bytes"]))
            timings["Vision " + key + " allocated B"].append(int(fields["alloc"]))
        elif "MPDevice" in line and "exact" in fields:
            key = fields["lang"] + "-" + fields["px"]
            exact[key].append(int(fields["exact"]))
            if fields["trial"] != "0":
                timings["OCR warm ms"].append(int(fields["ms"]))
                timings["OCR " + key + " warm ms"].append(int(fields["ms"]))
        elif fields.get("stage") == "request_prep" and fields.get("provider") == "vision":
            prep.append(int(fields["us"]))

    # Three warm-up calls and twenty measured calls per image.
    if len(prep) != 46 or set(digests) != {"6", "45"} or any(len(v) != 1 for v in digests.values()):
        raise ValueError("Incomplete or inconsistent Vision fixture")
    timings["Vision 6 prep us"] = prep[3:23]
    timings["Vision 45 prep us"] = prep[26:]
    if len(exact) != 6 or any(len(v) != 4 for v in exact.values()):
        raise ValueError("Incomplete OCR fixture")
    if len(timings) != 20:
        raise ValueError("Missing timing series")
    for name, data in timings.items():
        expected = 18 if name == "OCR warm ms" else (3 if name.startswith("OCR ") else 20)
        if len(data) != expected:
            raise ValueError("Incomplete " + name)
        samples[tag[0]][name].extend(data)
    payloads.append(digests)
    for name, scores in exact.items():
        accuracy[tag[0]][name] += sum(scores)
    print(tag, "OCR exact", sum(map(sum, exact.values())), "of 48", flush=True)


def run():
    if adb("shell", "getprop", "ro.kernel.qemu") != "1":
        raise RuntimeError("Requires the disposable emulator")
    package = "com.raad.mangatranslator.perf"
    samples = {k: defaultdict(list) for k in "AB"}
    accuracy = {k: defaultdict(int) for k in "AB"}
    payloads = []
    for tag in ("A1", "B1", "B2", "A2"):
        measure(tag, package + ".lab" if tag.startswith("A") else package,
                samples, payloads, accuracy)
    if not all(v == payloads[0] for v in payloads):
        raise ValueError("Encoded Gemini request changed")
    table = [
        "## API 34 isolated comparison (A B B A)",
        "",
        "A is the field-tested complete-response candidate (e67b7501). B is the indexed fallback-batch candidate. No external translation calls.",
        "Vision request byte counts and SHA-256 match across all four runs.",
        "",
        "| Metric | n each | A median | B median | A P95 | B P95 | Median reduction |",
        "|---|---:|---:|---:|---:|---:|---:|",
    ]
    for name in sorted(samples["A"]):
        a, b = (sorted(samples[k][name]) for k in "AB")
        x, y = statistics.median(a), statistics.median(b)
        i = math.ceil(len(a) * .95) - 1
        change = f"{1-y/x:.1%}" if x else "n/a"
        table.append(f"| {name} | {len(a)} | {x:g} | {y:g} | {a[i]} | {b[i]} | {change} |")
    table += ["", "OCR exact matches out of 16 lines per script and size", ""]
    for key in sorted(accuracy["A"]):
        table.append(f"- {key} A {accuracy['A'][key]}, B {accuracy['B'][key]}")
    report = "\n".join(table) + "\n"
    REPORT_DIR.mkdir(parents=True, exist_ok=True)
    (REPORT_DIR / "comparison.md").write_text(report)
    (REPORT_DIR / "samples.json").write_text(json.dumps({"timings": samples, "ocr_exact": accuracy}, indent=2) + "\n")
    print(report)
    with Path(os.environ.get("GITHUB_STEP_SUMMARY", "comparison.md")).open("a") as out:
        out.write(report)
    if any(accuracy["B"][k] < v for k, v in accuracy["A"].items()):
        raise ValueError("OCR exact-match regression")


if __name__ == "__main__":
    run()
