import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
HOST = (ROOT / "android-app/src/main/java/io/github/xyz1001/pdsync/android/MainActivity.java").read_text()
BRIDGE = (ROOT / "android-app/src/main/kotlin/io/github/xyz1001/pdsync/android/AndroidOnboardingComposition.kt").read_text()


class HomeDeleteContract(unittest.TestCase):
    def test_production_bridge_and_guarded_callback(self):
        self.assertIn("canDeleteSnapshot = canDeleteSnapshot", BRIDGE)
        self.assertIn("isCurrentHomeAction(owner) && canDeleteHomeSnapshot() && hasHomeSnapshot(snapshotId)", HOST)
        self.assertIn("this.history.getSimple() != null", HOST)
        self.assertIn("this.connection == SyncRuntime.currentConnection()", HOST)

    def test_full_refresh_and_uncertain_outcome_invalidate_history(self):
        delete = HOST[HOST.index("private void deleteHomeSnapshot("):HOST.index("private boolean canHomeRestore()")]
        self.assertIn("owner.deleteHistory(observed, snapshotId)", delete)
        self.assertIn("owner.inspectHomeHistory()", delete)
        self.assertIn("this.history = null", delete)
        self.assertIn("CLOUD_SAVE_DELETE_UNCONFIRMED", delete)
        self.assertIn("result.committed", delete)
        self.assertIn("snapshotId.equals(this.selected)", delete)
        self.assertIn("this.explicitHomeSelection == null || !hasHomeSnapshot(this.selected)", delete)
        self.assertIn("result.failure instanceof pdsync.SaveDeletionUnconfirmedException", delete)
        self.assertIn("if (result.committed || unconfirmed)", delete)
        self.assertIn("CLOUD_SAVE_DELETE_FAILED", delete)
        self.assertIn("deletedExplicitSelection && this.history.getDefaultSnapshot() != null", delete)
        self.assertIn("this.feedbackError = false", delete)

    def test_worker_foreground_and_receipt_checks_do_not_depend_on_busy(self):
        foreground = HOST[HOST.index("private boolean isForegroundHome()"):HOST.index("private HomeActionContext currentHomeContext")]
        receipt = HOST[HOST.index("private boolean currentOperationReceipt("):HOST.index("private boolean isStaleOperationReceipt")]
        self.assertNotIn("busy", foreground)
        self.assertNotIn("busy", receipt)


if __name__ == "__main__":
    unittest.main()
