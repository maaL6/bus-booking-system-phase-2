import unittest

import summarize as s


def step(rate, p95, error_rate=0.0, dropped=0):
    return {"rate": rate, "p95": p95, "error_rate": error_rate, "dropped": dropped}


def metric(values):
    return {"values": values}


class CapacityTest(unittest.TestCase):
    def test_capacity_is_highest_step_meeting_slo(self):
        steps = [step(50, 100), step(100, 200), step(200, 400)]
        self.assertEqual(s.capacity(steps, 300, 0.01), 100)

    def test_capacity_stops_at_first_failing_step(self):
        steps = [step(50, 100), step(100, 900), step(200, 100)]
        self.assertEqual(s.capacity(steps, 300, 0.01), 50)

    def test_capacity_none_when_first_step_fails(self):
        self.assertIsNone(s.capacity([step(50, 900), step(100, 100)], 300, 0.01))

    def test_step_that_dropped_iterations_never_counts(self):
        # The offered rate was not reached, so its latency understates the real one.
        steps = [step(50, 100), step(100, 100, dropped=7), step(200, 100)]
        self.assertEqual(s.capacity(steps, 300, 0.01), 50)

    def test_step_over_the_error_budget_fails(self):
        steps = [step(50, 100), step(100, 100, error_rate=0.02)]
        self.assertEqual(s.capacity(steps, 300, 0.01), 50)

    def test_steps_are_ordered_by_rate(self):
        steps = [step(200, 400), step(50, 100), step(100, 200)]
        self.assertEqual(s.capacity(steps, 300, 0.01), 100)


class SummaryParsingTest(unittest.TestCase):
    def summary(self):
        return {"metrics": {
            "req_total{scenario:step_50,kind:search_route}": metric({"count": 3000}),
            "req_failed{scenario:step_50,kind:search_route}": metric({"count": 1500}),
            "lat_ok{scenario:step_50,kind:search_route}": metric(
                {"count": 1500, "med": 20.0, "p(95)": 80.0, "p(99)": 120.0}),
            "resp_bytes{scenario:step_50,kind:search_route}": metric({"avg": 2048.0}),
            "req_total{scenario:step_50}": metric({"count": 3000}),
            "req_failed{scenario:step_50}": metric({"count": 1500}),
            "lat_ok{scenario:step_50}": metric({"count": 1500, "med": 20.0, "p(95)": 80.0, "p(99)": 120.0}),
            "dropped_iterations{scenario:step_50}": metric({"count": 4}),
            "http_req_duration": metric({"p(95)": 1.0}),
        }}

    def test_metric_key_is_split_into_name_and_tags(self):
        self.assertEqual(s.parse_metric_key("lat_ok{scenario:step_50,kind:trip_detail}"),
                         ("lat_ok", {"scenario": "step_50", "kind": "trip_detail"}))
        self.assertEqual(s.parse_metric_key("http_reqs"), ("http_reqs", {}))

    def test_latency_percentiles_use_successful_requests_only(self):
        # Half the requests failed fast; p95 still comes from lat_ok, and the error rate stands next to it.
        rows = s.step_rows(self.summary(), step_seconds=60)
        row = [r for r in rows if r["kind"] == "search_route"][0]
        self.assertEqual(row["p95"], 80.0)
        self.assertEqual(row["error_rate"], 0.5)
        self.assertEqual(row["ok_rps"], 25.0)

    def test_response_size_column_present_per_kind(self):
        rows = s.step_rows(self.summary(), step_seconds=60)
        row = [r for r in rows if r["kind"] == "search_route"][0]
        self.assertEqual(row["resp_bytes"], 2048.0)

    def test_all_kinds_row_carries_rate_and_dropped_iterations(self):
        rows = s.step_rows(self.summary(), step_seconds=60)
        row = [r for r in rows if r["kind"] == "all"][0]
        self.assertEqual(row["step"], "step_50")
        self.assertEqual(row["rate"], 50)
        self.assertEqual(row["dropped"], 4)


class RunAggregationTest(unittest.TestCase):
    def test_median_of_three_runs(self):
        self.assertEqual(s.median_of_runs([10, 30, 20]), (20, 10, 30))

    def test_median_ignores_missing_values(self):
        self.assertEqual(s.median_of_runs([None, 5]), (5, 5, 5))
        self.assertEqual(s.median_of_runs([]), (None, None, None))

    def test_run_with_seat_violation_is_invalid(self):
        self.assertTrue(s.run_is_invalid({"seatViolations": 3}))
        self.assertFalse(s.run_is_invalid({"seatViolations": 0}))
        self.assertFalse(s.run_is_invalid({"seatViolations": None}))

    def test_host_is_noisy_when_other_processes_use_a_lot_of_cpu(self):
        # Other work on the load-test machine slows the containers down and voids the comparison.
        busy = [{"name": "host-other", "cpu": 900.0, "mem_mib": None}, {"name": "host-other", "cpu": 880.0, "mem_mib": None}]
        calm = [{"name": "host-other", "cpu": 25.0, "mem_mib": None}, {"name": "k6", "cpu": 700.0, "mem_mib": 1.0}]
        self.assertTrue(s.noisy_host(busy, cpu_limit=150.0))
        self.assertFalse(s.noisy_host(calm, cpu_limit=150.0))
        self.assertFalse(s.noisy_host([], cpu_limit=150.0))

    def test_step_cpu_is_aligned_to_the_end_of_the_run(self):
        # Setup (logins) delays the first step by an unknown time; the last step ends when k6 exits.
        stats = []
        for t in range(100, 130):  # setup 100..109, step A 110..119, step B 120..129
            cpu = 0.0 if t < 110 else (20.0 if t < 120 else 50.0)
            stats.append({"t": t, "name": "busbooking-perf-backend-1", "cpu": cpu, "mem_mib": 1.0})
            stats.append({"t": t, "name": "busbooking-perf-backend-2", "cpu": cpu, "mem_mib": 1.0})
            stats.append({"t": t, "name": "k6", "cpu": 5.0, "mem_mib": 1.0})
        usage = s.step_cpu(stats, [100, 200], 10)
        self.assertAlmostEqual(usage[100]["backend"], 40.0)
        self.assertAlmostEqual(usage[200]["backend"], 100.0)
        self.assertEqual(s.step_cpu([], [100], 10), {})

    def test_generator_limited_when_k6_cpu_is_high(self):
        stats = [{"name": "k6", "cpu": 950.0, "mem_mib": 100.0}, {"name": "k6", "cpu": 990.0, "mem_mib": 100.0}]
        self.assertTrue(s.generator_limited(stats, cpu_limit=800.0))
        self.assertFalse(s.generator_limited([{"name": "k6", "cpu": 120.0, "mem_mib": 1.0}], cpu_limit=800.0))

    def test_resources_sum_replicas_of_one_service(self):
        stats = [
            {"t": 1, "name": "busbooking-perf-backend-1", "cpu": 40.0, "mem_mib": 300.0},
            {"t": 1, "name": "busbooking-perf-backend-2", "cpu": 20.0, "mem_mib": 310.0},
            {"t": 2, "name": "busbooking-perf-backend-1", "cpu": 60.0, "mem_mib": 320.0},
            {"t": 2, "name": "busbooking-perf-backend-2", "cpu": 40.0, "mem_mib": 330.0},
            {"t": 1, "name": "busbooking-db", "cpu": 150.0, "mem_mib": 500.0},
        ]
        usage = s.resources(stats)
        self.assertEqual(usage["backend"]["cpu_mean"], 80.0)
        self.assertEqual(usage["backend"]["mem_peak_mib"], 650.0)
        self.assertEqual(usage["postgres"]["cpu_mean"], 150.0)

    def test_both_gateways_count_as_one_service_and_pools_stay_apart(self):
        self.assertEqual(s.service_of("busbooking-perf-gateway-1"), "gateway")
        self.assertEqual(s.service_of("busbooking-perf-gateway-2-1"), "gateway")
        self.assertEqual(s.service_of("busbooking-perf-backend-2"), "backend")
        self.assertEqual(s.service_of("busbooking-perf-backend-read-1"), "backend-read")
        self.assertEqual(s.service_of("busbooking-perf-edge-lb-1"), "edge-lb")
        stats = [
            {"t": 1, "name": "busbooking-perf-gateway-1", "cpu": 30.0, "mem_mib": 200.0},
            {"t": 1, "name": "busbooking-perf-gateway-2-1", "cpu": 20.0, "mem_mib": 210.0},
        ]
        self.assertEqual(s.resources(stats)["gateway"]["cpu_mean"], 50.0)

    def test_memory_strings_are_converted_to_mib(self):
        self.assertEqual(s.to_mib("512MiB"), 512.0)
        self.assertEqual(s.to_mib("1.5GiB"), 1536.0)
        self.assertEqual(s.to_mib("2048KiB"), 2.0)


if __name__ == "__main__":
    unittest.main()
