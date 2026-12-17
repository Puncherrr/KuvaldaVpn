import tempfile
import unittest
from pathlib import Path
from uuid import uuid4

import app


def settings(directory, rate_limit=2):
    root = Path(directory)
    return app.Settings(
        profile_directory=root / "profiles",
        database_path=root / "profiles.sqlite3",
        rate_limit_per_ip=rate_limit,
        rate_limit_salt=b"test salt with enough entropy",
    )


class ProvisionerTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.settings = settings(self.temp_dir.name)
        self.settings.profile_directory.mkdir()
        self.provisioner = app.Provisioner(self.settings)

    def tearDown(self):
        self.temp_dir.cleanup()

    def add_profile(self, name, content):
        (self.settings.profile_directory / name).write_text(content, encoding="utf-8")

    def test_same_installation_always_gets_the_same_profile(self):
        first_profile = "[Interface]\nPrivateKey = first\n"
        self.add_profile("first.conf", first_profile)
        installation_id = str(uuid4())

        first_status, first = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100000)
        self.add_profile("second.conf", "[Interface]\nPrivateKey = second\n")
        second_status, second = self.provisioner.provision(
            installation_id, "192.0.2.1", now=100001)

        self.assertEqual(first_status, 201)
        self.assertEqual(second_status, 200)
        self.assertEqual(first["profile"], first_profile)
        self.assertEqual(second["profile"], first_profile)

    def test_each_installation_gets_a_unique_profile(self):
        first_profile = "[Interface]\nPrivateKey = first\n"
        second_profile = "[Interface]\nPrivateKey = second\n"
        self.add_profile("first.conf", first_profile)
        self.add_profile("second.conf", second_profile)

        _, first = self.provisioner.provision(
            str(uuid4()), "192.0.2.1", now=100000)
        _, second = self.provisioner.provision(
            str(uuid4()), "192.0.2.2", now=100001)

        self.assertNotEqual(first["profile"], second["profile"])
        self.assertEqual({first["profile"], second["profile"]},
                         {first_profile, second_profile})

    def test_rate_limit_applies_to_new_installations(self):
        self.add_profile("first.conf", "profile one")
        self.add_profile("second.conf", "profile two")
        self.add_profile("third.conf", "profile three")
        self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100000)
        self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100001)

        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision(str(uuid4()), "192.0.2.3", now=100002)

        self.assertEqual(error.exception.status, 429)

    def test_empty_pool_returns_service_unavailable(self):
        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision(str(uuid4()), "192.0.2.4", now=100000)

        self.assertEqual(error.exception.status, 503)

    def test_invalid_installation_id_is_rejected(self):
        self.add_profile("first.conf", "profile one")

        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision("not-a-uuid", "192.0.2.5", now=100000)

        self.assertEqual(error.exception.status, 400)

    def test_removing_a_file_preserves_existing_assignment_only(self):
        assigned_profile = "assigned profile"
        unused_profile = "unused profile"
        self.add_profile("assigned.conf", assigned_profile)
        self.add_profile("unused.conf", unused_profile)
        _, assigned = self.provisioner.provision(
            str(uuid4()), "192.0.2.6", now=100000)
        for path in self.settings.profile_directory.glob("*.conf"):
            if path.read_text(encoding="utf-8") != assigned["profile"]:
                path.unlink()

        with self.assertRaises(app.ApiError) as error:
            self.provisioner.provision(str(uuid4()), "192.0.2.7", now=100001)

        self.assertEqual(error.exception.status, 503)


if __name__ == "__main__":
    unittest.main()
