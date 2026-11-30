package pdsync

import pdsync.i18n.CoreMessages
/** The persisted decision gate is independent of the visible page or a canceled dialog. */
object OnboardingGate {
 @JvmStatic fun resumedProgress(progress: OnboardingProgress, trustedTarget: Boolean, hasBaseline: Boolean): OnboardingProgress = when {
  !trustedTarget -> OnboardingProgress.PENDING
  // Explicit setup completion (including BOTH_EMPTY) is not a claim of sync ancestry.
  // Only legacy settings need a real baseline to infer a returning setup decision.
  progress == OnboardingProgress.LEGACY -> if (hasBaseline) OnboardingProgress.COMPLETE else OnboardingProgress.PENDING
  else -> progress
 }
 /** A safety backup must not become the default selected restore target after successful setup. */
 @JvmStatic fun homeSelection(baselineId: String?, tipSnapshots: Map<String, String>): String? =
  if (baselineId != null && tipSnapshots.keys == setOf(baselineId)) tipSnapshots[baselineId] else null
 /** An incomplete comparison carries no proven local count; zero would falsely imply emptiness. */
 @JvmStatic fun localFileCountLabel(kind: OnboardingKind, count: Int, retryablePending: Boolean): String =
  if (kind == OnboardingKind.BLOCKED && !retryablePending) CoreMessages.FILE_COUNT_HAS_NOT_YET_BEEN_VERIFIED.text() else if (count == 1) CoreMessages.ONE_FILE.text() else CoreMessages.TEXT_1_S_FILES.text(count)
 @JvmStatic fun allowsAutomatic(progress: OnboardingProgress?, wizardActive: Boolean, cloudVerified: Boolean): Boolean =
  progress == OnboardingProgress.COMPLETE && !wizardActive && cloudVerified
}

/** Only a successfully verified empty comparison may use the no-action completion screen. */
object EmptySetupCompletion {
 val message get() = CoreMessages.SETUP_COMPLETE.text()
 @JvmStatic fun isEmpty(kind: OnboardingKind?, blocker: String?) = kind == OnboardingKind.BOTH_EMPTY && blocker == null
 @JvmStatic fun canNavigate(pageActive: Boolean, busy: Boolean) = pageActive && !busy
 @JvmStatic fun canFinish(kind: OnboardingKind?, blocker: String?, pageActive: Boolean, busy: Boolean, configured: Boolean) =
  isEmpty(kind, blocker) && canNavigate(pageActive, busy) && configured
}

/** A fresh verified comparison, never setup completion or equal bytes, permits automatic writes. */
object AutomaticUploadEligibility {
 @JvmStatic fun allows(c: OnboardingComparison): Boolean {
  if (c.verification != RemoteVerification.OBJECTS_VERIFIED) return false
  if (c.observedTips.size > 1) return false
  if (c.retryablePending) {
   val pending = c.pendingCommit ?: return false
   val graph = c.graph ?: return false
   val parents = pending.parents.flatMap { parent ->
    val ids = graph.resolveParentIds(parent)
    if (ids.isEmpty()) return false
    ids.map { id -> contentSha256(graph.commits[id]?.snapshot?.files ?: return false) }
   }.toSet()
   val observed = c.observedTips.map { id -> contentSha256(graph.commits[id]?.snapshot?.files ?: return false) }.toSet()
   return observed == parents || c.observedTips == setOf(pending.id)
  }
  if (c.kind == OnboardingKind.BLOCKED || c.localFiles.isEmpty()) return false
  return c.kind == OnboardingKind.LOCAL_ONLY ||
   c.kind == OnboardingKind.DIFFERENT && c.baselineLineage == OnboardingLineage.SAME_TIP
 }
}
