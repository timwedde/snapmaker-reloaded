#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.11"
# dependencies = []
# ///
"""Summarize opt-in ArtisanLatency logcat captures; never connects to a device."""
import argparse
import collections
import json
import statistics

FIELDS = "set id request_bytes response_bytes start locked encoded write_locked write_start write_end write_resumed write_cleanup_start write_cleanup_end await_start read_end decode_start decode_end matched resumed cleanup_start cleanup_end end".split()


def summarize(path):
    groups = collections.defaultdict(list)
    with open(path) as source:
        for line in source:
            if "QUERY," in line:
                set_id, command_id, start, end = map(int, line.split("QUERY,", 1)[1].strip().split(","))
                rows = groups.get(f"{set_id:02x}:{command_id:02x}")
                if rows and start <= rows[-1]['start'] <= rows[-1]['end'] <= end:
                    rows[-1]['query_start'] = start
                    rows[-1]['query_end'] = end
                continue
            if "REQUEST," not in line:
                continue
            values = [int(value) for value in line.split("REQUEST,", 1)[1].strip().split(",")]
            if len(values) != len(FIELDS):
                raise ValueError("Unexpected request timing format")
            row = dict(zip(FIELDS, values))
            groups[f"{row['set']:02x}:{row['id']:02x}"].append(row)
    result = {}
    for command, rows in groups.items():
        def ms(a, b):
            return [(r[b] - r[a]) / 1e6 for r in rows]

        # The middle span also contains UART-driver buffering and reader wakeup;
        # do not label it exclusively controller time or add overlapping cleanup spans.
        spans = {
            "total": ms("start", "end"),
            "coordination_dispatch_and_queue": ms("start", "locked"),
            "before_native_write": ms("start", "write_start"),
            "native_write": ms("write_start", "write_end"),
            "write_return_to_final_read": ms("write_end", "read_end"),
            "after_final_read": ms("read_end", "end"),
            "io_dispatch": ms("write_locked", "write_start"),
            "writer_return_dispatch": ms("write_end", "write_resumed"),
            "write_cleanup": ms("write_cleanup_start", "write_cleanup_end"),
            "final_chunk_decode": ms("decode_start", "decode_end"),
            "reply_delivery": ms("matched", "resumed"),
            "request_cleanup": ms("cleanup_start", "cleanup_end"),
            "caller_return": ms("cleanup_end", "end"),
        }
        spans["host_outside_transport_wait"] = [
            (r['write_end'] - r['start'] + r['end'] - r['read_end']) / 1e6 for r in rows]
        query_rows = [r for r in rows if 'query_start' in r]
        if query_rows:
            spans['dashboard_query'] = [(r['query_end'] - r['query_start']) / 1e6 for r in query_rows]
        result[command] = {
            "samples": len(rows),
            "request_bytes": sorted({r['request_bytes'] for r in rows}),
            "response_bytes": sorted({r['response_bytes'] for r in rows}),
            "milliseconds": {name: {
                "median": round(statistics.median(values), 3),
                "mean": round(statistics.mean(values), 3),
                "p95": round(sorted(values)[min(len(values) - 1, int(len(values) * .95))], 3),
            } for name, values in spans.items()},
        }
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log")
    args = parser.parse_args()
    print(json.dumps(summarize(args.log), indent=2))
