import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch


MODULE_PATH = Path(__file__).resolve().parents[1] / "deploy" / "collect-upstream-finance.py"
SPEC = importlib.util.spec_from_file_location("collect_upstream_finance", MODULE_PATH)
collector = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(collector)


class UpstreamBalanceCollectionTest(unittest.TestCase):
    @patch.object(collector, "fetch")
    def test_finance_excluded_channel_still_collects_wallet_balance(self, fetch):
        fetch.return_value = {"mode": "quota_limited", "balance": 18.5}
        channel = {
            "id": 38,
            "name": "excluded channel",
            "base_url": "https://sub2api.example",
            "key": "channel-key",
            "models": "model-a",
            "skip_finance": True,
        }

        sample = collector.collect(channel)

        self.assertTrue(sample["ignored"])
        self.assertEqual(sample["provider"], "sub2api")
        self.assertEqual(sample["balance"], 18.5)
        self.assertNotIn("model_costs", sample)
        self.assertEqual(fetch.call_count, 1)


if __name__ == "__main__":
    unittest.main()
