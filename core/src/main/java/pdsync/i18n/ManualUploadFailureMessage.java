package pdsync.i18n;

import pdsync.DiagnosticAction;
import pdsync.WebDavException;

/** Presentation only; never alters the original failure or its diagnostics. */
public final class ManualUploadFailureMessage {
    private ManualUploadFailureMessage() {}

    public static UiText find(DiagnosticAction action, boolean officialAccount, Throwable failure) {
        if (action != DiagnosticAction.PUSH) return null;
        // The first typed WebDAV failure is authoritative, even if another is nested inside it.
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof WebDavException) {
                WebDavException dav = (WebDavException) failure;
                if (!"PUT".equals(dav.getMethod())) return null;
                if (dav.getStatusCode() == 507) return AndroidMessages.MANUAL_UPLOAD_STORAGE_FULL;
                if (dav.getStatusCode() == 405 && officialAccount) return AndroidMessages.MANUAL_UPLOAD_QUOTA_POSSIBLE;
                return null;
            }
        }
        return null;
    }
}
