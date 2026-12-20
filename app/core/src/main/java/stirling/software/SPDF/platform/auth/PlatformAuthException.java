package stirling.software.SPDF.platform.auth;

/**
 * Fail-closed authentication or authorization failure carrying the exact HTTP status code (401 or
 * 403) and canonical machine-readable error code.
 */
public class PlatformAuthException extends RuntimeException {

    private final int httpStatus;
    private final String errorCode;

    public PlatformAuthException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
