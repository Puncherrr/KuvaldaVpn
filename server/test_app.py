import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

import app


def current_profile(private_key):
    return (
        "[Interface]\n"
        f"PrivateKey = {private_key}\n"
        "Jc = 4\n"
        "Endpoint = 162.159.192.17:500\n"
    )


class WarpConfigTests(unittest.TestCase):
    @patch("app.random.choice", side_effect=["162.159.192", 4500])
    @patch("app.random.randint", return_value=17)
    @patch("app.urllib.request.urlopen")
    def test_generated_config_has_ipv4_awg_settings_and_alternative_endpoint(
            self, urlopen, choose_octet, choose_endpoint_values):
        response = {
            "config": {
                "interface": {"addresses": {"v4": "172.16.0.2"}},
                "peers": [{"public_key": "warp-public-key"}],
            }
        }
        urlopen.return_value.__enter__.return_value = io.BytesIO(
            json.dumps(response).encode("utf-8"))

        profile = app.generate_warp_awg_config()

        self.assertIn("Address = 172.16.0.2/32\n", profile)
        self.assertIn("DNS = 1.1.1.1\n", profile)
        self.assertIn("AllowedIPs = 0.0.0.0/0\n", profile)
        self.assertNotIn("1.0.0.1", profile)
        self.assertNotIn("::/0", profile)
        self.assertNotIn("/128", profile)
        self.assertIn("MTU = 1340\n", profile)
        self.assertIn("Jc = 4\n", profile)
        self.assertIn("Jmin = 30\n", profile)
        self.assertIn("Jmax = 60\n", profile)
        self.assertIn("S1 = 0\nS2 = 0\n", profile)
        self.assertIn("H1 = 1\nH2 = 2\nH3 = 3\nH4 = 4\n", profile)
        self.assertIn("PersistentKeepalive = 15\n", profile)
        self.assertIn("Endpoint = 162.159.192.17:4500\n", profile)
        self.assertNotIn("cloudflareclient.com", profile)
        choose_octet.assert_called_once_with(2, 250)
        self.assertEqual(choose_endpoint_values.call_args_list, [
            unittest.mock.call(app.WARP_ENDPOINT_PREFIXES),
            unittest.mock.call(app.WARP_ENDPOINT_PORTS),
        ])


def settings(directory, rate_limit=2):
    root = Path(directory)
    return app.Settings(
        database_path=root / "profiles.sqlite3",
        rate_limit_per_ip=rate_limit,
        rate_limit_salt=b"test salt with enough entropy",
    )


class ProvisionerTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.settings = settings(self.temp_dir.name)
        self.provisioner = app.Provisioner(self.settings)

    def tearDown(self):
        self.temp_dir.cleanup()

    @patch("app.generate_warp_awg_config", return_value=current_profile("first"))
    def test_same_installation_returns_saved_profile(self, generate):
        installation_id = str(uuid4())

        first_status, first = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100000)
        second_status, second = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100001)

        self.assertEqual(first_status, 201)
        self.assertEqual(second_status, 200)
        self.assertEqual(first["profile"], second["profile"])
        generate.assert_called_once_with()

    @patch("app.generate_warp_awg_config", side_effect=[
        "[Interface]\nPrivateKey = old\nEndpoint = engage.cloudflareclient.com:2408\n",
        current_profile("refreshed"),
    ])
    def test_existing_standard_profile_is_migrated_to_awg_profile(self, generate):
        installation_id = str(uuid4())
        self.provisioner.provision(
            installation_id, "192.0.2.1", now=100000)

        status, migrated = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100001)

        self.assertEqual(status, 200)
        self.assertEqual(migrated["profile"], current_profile("refreshed"))
        self.assertEqual(generate.call_count, 2)

    @patch("app.generate_warp_awg_config",
           side_effect=[current_profile("first"),
                        current_profile("refreshed")])
    def test_force_refresh_replaces_saved_profile(self, generate):
        installation_id = str(uuid4())
        self.provisioner.provision(
            installation_id, "192.0.2.1", now=100000)

        status, refreshed = self.provisioner.provision(
            installation_id, "192.0.2.1", force_refresh=True, now=100001)

        self.assertEqual(status, 201)
        self.assertIn("refreshed", refreshed["profile"])
        self.assertEqual(generate.call_count, 2)

    @patch("app.generate_warp_awg_config",
           side_effect=[current_profile("one"),
                        current_profile("two"),
                        current_profile("three")])
    def test_force_refresh_cannot_bypass_daily_issue_limit(self, generate):
        installation_id = str(uuid4())
        self.provisioner.provision(
            installation_id, "192.0.2.1", now=100000)
        self.provisioner.provision(
            installation_id, "192.0.2.1", force_refresh=True, now=100001)

        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision(
                installation_id, "192.0.2.1", force_refresh=True, now=100002)

        self.assertEqual(error.exception.status, 429)
        status, saved = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100003)
        self.assertEqual(status, 200)
        self.assertEqual(saved["profile"], current_profile("two"))
        self.assertEqual(generate.call_count, 2)

    @patch("app.generate_warp_awg_config",
           side_effect=["[Interface]\nPrivateKey = first\n",
                        "[Interface]\nPrivateKey = second\n"])
    def test_different_installations_get_different_profiles(self, generate):
        _, first = self.provisioner.provision(
            str(uuid4()), "192.0.2.1", now=100000)
        _, second = self.provisioner.provision(
            str(uuid4()), "192.0.2.2", now=100001)

        self.assertNotEqual(first["profile"], second["profile"])
        self.assertEqual(generate.call_count, 2)

    @patch("app.generate_warp_awg_config",
           side_effect=["profile one", "profile two", "profile three"])
    def test_rate_limit_applies_to_new_profiles(self, generate):
        self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100000)
        self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100001)

        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100002)

        self.assertEqual(error.exception.status, 429)

    def test_invalid_installation_id_is_rejected(self):
        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision("not-a-uuid", "192.0.2.5", now=100000)

        self.assertEqual(error.exception.status, 400)


if __name__ == "__main__":
    unittest.main()
