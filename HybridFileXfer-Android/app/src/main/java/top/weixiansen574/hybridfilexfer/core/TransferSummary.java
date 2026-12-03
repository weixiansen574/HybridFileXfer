package top.weixiansen574.hybridfilexfer.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class TransferSummary {
    private static final int MAX_DETAILS = 100;
    private static final int MAX_DETAIL_LENGTH = 1024;

    public long completedFiles, skippedFiles, failedFiles, transferredBytes, resumedBytes;
    /** 按去重后的独立文件数统计最终结果，多轮重传校验不会重复累加文件总数。 */
    public long verifiedFiles, verificationFailedFiles, unverifiedFiles, retriedFiles;
    public int verificationRounds;
    public boolean cancelled, verificationStopped, verificationEnabled;
    private final List<String> failureDetails = new ArrayList<>();
    public final List<String> failures = Collections.unmodifiableList(failureDetails);
    public final List<String> warnings = new ArrayList<>();

    synchronized void addFailure(String path, String message) {
        failedFiles++;
        if (failureDetails.size() < MAX_DETAILS) {
            // Bound each input before concatenating potentially long paths and error messages.
            String detail = limitDetail(path) + ": " + limitDetail(message);
            failureDetails.add(limitDetail(detail));
        } else if (failedFiles == MAX_DETAILS + 1) {
            failureDetails.set(MAX_DETAILS - 1, "Additional file failures were omitted.");
        }
    }

    private static String limitDetail(String detail) {
        return detail.length() > MAX_DETAIL_LENGTH ? detail.substring(0, MAX_DETAIL_LENGTH) : detail;
    }

    public void addWarning(String warning) {
        if (warnings.size() < MAX_DETAILS) warnings.add(limitDetail(warning));
        else warnings.set(MAX_DETAILS - 1, "Additional filesystem warnings were omitted.");
    }

    public boolean isSuccessful() {
        return !cancelled && !verificationStopped && failedFiles == 0 && unverifiedFiles == 0;
    }
}
