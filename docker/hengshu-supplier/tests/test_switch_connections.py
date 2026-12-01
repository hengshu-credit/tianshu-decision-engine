import io
import json
from pathlib import Path
import sys
import unittest

HERE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(HERE / "integration"))
from project_archive import Project
from switch_connections import connections


class ExistingSupplierConnectionsTest(unittest.TestCase):
    def setUp(self):
        sample = HERE.parent / "rule-engine-mysql/credit-review-example/HENGSHUCREDIT.zip"
        self.source, self.live = Project(sample), Project(sample)
        self.installation = dict.fromkeys(
            ("db_ro", "sftp_password", "sftp_known_hosts", "fraud_sign_private", "fraud_encrypt_public",
             "multi", "black", "late", "income", "credit", "court", "pboc"), "synthetic-test-secret")
        self.installation.update(tenant="demo", pboc_username="pboc_client", db_database="hengshu_demo",
                                 db_host="hengshu-supplier", db_port=3306, db_username="hs_demo_ro",
                                 sftp_host="hengshu-supplier", sftp_port=22084, sftp_username="demo_reports",
                                 http_url="http://hengshu-supplier:28084")

    def test_restores_site_ids_and_uses_frozen_approval_credential_representation(self):
        row = self.live.resources.pop("EXTERNAL_API:6")
        row["configuration"]["id"] = 301
        row["key"] = "EXTERNAL_API:301"
        self.live.resources[row["key"]] = row
        data, options, matched = connections(self.source, self.live, self.installation, 2)
        private = Project(io.BytesIO(data)).resources
        self.assertEqual("HS_API_FRAUD", matched["EXTERNAL_API:301"])
        self.assertEqual(18, len(matched))
        self.assertEqual([], private["PROJECT:2"]["pageSettings"])
        self.assertEqual(2, options["targetProjectId"])
        token = private["EXTERNAL_DATASOURCE:1"]["configuration"]["authConfig"]
        self.assertIsInstance(token, str)
        self.assertEqual(self.installation["black"], json.loads(token)["token"]["value"])
        self.assertIsInstance(private["EXTERNAL_API:301"]["configuration"]["authApiConfig"], str)
        self.assertEqual("demo_reports", private["SFTP:1"]["configuration"]["username"])

    def test_rejects_wrong_project_and_wrong_datasource_in_same_project(self):
        with self.assertRaisesRegex(ValueError, "目标项目"):
            connections(self.source, self.live, self.installation, 3)
        self.live.resources["EXTERNAL_API:6"]["configuration"]["datasourceId"] = 8
        with self.assertRaisesRegex(ValueError, "HS_API_FRAUD"):
            connections(self.source, self.live, self.installation, 2)
