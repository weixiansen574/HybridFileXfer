package top.weixiansen574.hybridfilexfer.core.ipc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified additive v2 IPC DTOs shared identically by PC JSON-RPC 2.0 and Android AIDL bridges.
 *
 * <p>Strictly Java 8 POJOs (major 52): zero {@code java.time}, zero UI/Android/PrintStream types.</p>
 */
public final class IpcV2Dtos {
    private IpcV2Dtos() {
    }

    // ---- 1. Schema & Capability Negotiation ----

    public static class IpcNegotiationRequest {
        public Integer minIpcSchemaVersion;
        public Integer maxIpcSchemaVersion;
        public List<String> requestedCapabilities;

        public IpcNegotiationRequest() {
        }
    }

    public static class IpcNegotiationResult {
        public int ipcSchemaVersion;
        public List<Integer> supportedIpcSchemaVersions = new ArrayList<>();
        public List<String> capabilities = new ArrayList<>();
        public List<String> supportedMethods = new ArrayList<>();
        public List<String> supportedEvents = new ArrayList<>();
        public String engineRole;

        public IpcNegotiationResult() {
        }
    }

    // ---- 2. Diagnostics Ring & Sanitized Export ----

    public static class DiagnosticEvent {
        public Long sequence;
        public Long timestampEpochMs;
        public Long durationMicros;
        public String severity;
        public String component;
        public String code;
        public String message;
        public String sessionId;
        public Integer railId;
        public Long networkEpoch;
        public Map<String, String> attributes;

        public DiagnosticEvent() {
        }
    }

    public static class DiagnosticEventsQuery {
        public Long afterSequence;
        public Integer limit;
        public String severity;

        public DiagnosticEventsQuery() {
        }
    }

    public static class DiagnosticEventsPage {
        public List<DiagnosticEvent> events = new ArrayList<>();
        public Long nextSequence;
        public Long oldestSequence;
        public Long droppedCount;
        public Boolean hasMore;

        public DiagnosticEventsPage() {
        }
    }

    public static class SanitizedExportParams {
        public Long afterSequence;
        public Integer limit;
        public String format;

        public SanitizedExportParams() {
        }
    }

    public static class SanitizedDiagnosticExport {
        public String content;
        public String mimeType;
        public Long nextSequence;
        public Boolean hasMore;
        public Long droppedCount;
        public Integer redactionVersion;

        public SanitizedDiagnosticExport() {
        }
    }

    public static class DiagEventsAvailablePayload {
        public Long latestSequence;
        public Long droppedCount;

        public DiagEventsAvailablePayload() {
        }

        public DiagEventsAvailablePayload(Long latestSequence, Long droppedCount) {
            this.latestSequence = latestSequence;
            this.droppedCount = droppedCount;
        }
    }

    // ---- 3. Data-Driven Privilege / Auth Path Report ----

    public static class ChannelProbeFact {
        public String channelId;
        public String transport;
        public Boolean available;
        public Integer observedUid;
        public String status;
        public String failureCode;
        public Long elapsedMs;
        public List<String> capabilities;

        public ChannelProbeFact() {
        }
    }

    public static class AuthPathReport {
        public String requestedTier;
        public String effectiveTier;
        public String derivedTier;
        public String providerId;
        public String status;
        public List<String> capabilities = new ArrayList<>();
        public List<String> unlockedCapabilities;
        public List<ChannelProbeFact> channels;
        public String failureCode;
        public Long elapsedMs;
        public Boolean requiresUserAction;
        public RecoveryActionHint recoveryActionHint;

        public AuthPathReport() {
        }
    }

    // ---- 4. Transfer Policy, Decisions & Advisor Recommendations ----

    public static class TransferPolicyConfig {
        public Long revision;
        public String mode; // AUTO | MANUAL_OVERRIDE
        public String requestedTier; // T0 | T1 | T2 | T3
        public Map<String, Boolean> railEnabled = new LinkedHashMap<>();
        public Boolean usbAdbEnabled;
        public Boolean ncmEnabled;
        public Boolean usbRuntimeTuningEnabled;
        public Boolean wifiRuntimeTuningEnabled;
        public Boolean proxyCoordinationEnabled;
        public String socketBufferMode; // AUTO | FIXED
        public Integer socketReceiveBufferBytes;
        public Integer socketSendBufferBytes;
        public String schedulingMode; // AUTO | BALANCED | HIGH_THROUGHPUT | LOW_LATENCY

        public TransferPolicyConfig() {
        }

        public TransferPolicyConfig copy() {
            TransferPolicyConfig c = new TransferPolicyConfig();
            c.revision = this.revision;
            c.mode = this.mode;
            c.requestedTier = this.requestedTier;
            if (this.railEnabled != null) {
                c.railEnabled = new LinkedHashMap<>(this.railEnabled);
            }
            c.usbAdbEnabled = this.usbAdbEnabled;
            c.ncmEnabled = this.ncmEnabled;
            c.usbRuntimeTuningEnabled = this.usbRuntimeTuningEnabled;
            c.wifiRuntimeTuningEnabled = this.wifiRuntimeTuningEnabled;
            c.proxyCoordinationEnabled = this.proxyCoordinationEnabled;
            c.socketBufferMode = this.socketBufferMode;
            c.socketReceiveBufferBytes = this.socketReceiveBufferBytes;
            c.socketSendBufferBytes = this.socketSendBufferBytes;
            c.schedulingMode = this.schedulingMode;
            return c;
        }
    }

    public static class PolicyDecision {
        public String key;
        public String requestedValue;
        public String effectiveValue;
        public String reasonCode;
        public String requiredTier;

        public PolicyDecision() {
        }

        public PolicyDecision(String key, String requestedValue, String effectiveValue,
                              String reasonCode, String requiredTier) {
            this.key = key;
            this.requestedValue = requestedValue;
            this.effectiveValue = effectiveValue;
            this.reasonCode = reasonCode;
            this.requiredTier = requiredTier;
        }
    }

    public static class EffectivePolicyReport {
        public Long requestedRevision;
        public Long effectiveRevision;
        public TransferPolicyConfig effectiveConfig;
        public List<PolicyDecision> decisions = new ArrayList<>();
        public String rollbackState;

        public EffectivePolicyReport() {
        }
    }

    public static class TransferPolicyPatch {
        public String mode;
        public String requestedTier;
        public Map<String, Boolean> railEnabled;
        public Boolean usbAdbEnabled;
        public Boolean ncmEnabled;
        public Boolean usbRuntimeTuningEnabled;
        public Boolean wifiRuntimeTuningEnabled;
        public Boolean proxyCoordinationEnabled;
        public String socketBufferMode;
        public Integer socketReceiveBufferBytes;
        public Integer socketSendBufferBytes;
        public String schedulingMode;

        public TransferPolicyPatch() {
        }
    }

    public static class AdvisorRecommendation {
        public String id;
        public Long basedOnPolicyRevision;
        public Long basedOnNetworkEpoch;
        public String reasonCode;
        public String titleKey;
        public String detailKey;
        public String riskLevel;
        public Boolean requiresConfirmation;
        public TransferPolicyPatch patch;
        public String expectedBenefitKey;

        public AdvisorRecommendation() {
        }
    }

    public static class PolicyView {
        public TransferPolicyConfig config;
        public EffectivePolicyReport effectivePolicyReport;
        public AuthPathReport authPathReport;
        public List<AdvisorRecommendation> recommendations = new ArrayList<>();

        public PolicyView() {
        }
    }

    public static class PolicyMutationResult {
        public Boolean ok;
        public PolicyView policy;
        public String operationId;
        public String rollbackState;
        public RecoveryActionHint recoveryActionHint;

        public PolicyMutationResult() {
        }
    }

    public static class PolicySetParams {
        public Long expectedRevision;
        public TransferPolicyPatch patch;
        public Boolean confirmed;

        public PolicySetParams() {
        }
    }

    public static class PolicyApplyRecommendationParams {
        public String recommendationId;
        public Long expectedRevision;
        public Long expectedNetworkEpoch;
        public Boolean confirmed;

        public PolicyApplyRecommendationParams() {
        }
    }

    public static class PolicyEmergencyRollbackParams {
        public String reasonCode;

        public PolicyEmergencyRollbackParams() {
        }
    }

    // ---- 5. Routing Diagnostics & Proxy-Bypass Guidance Cards ----

    public static class RoutingDirectionResult {
        public String direction; // PC_TO_ANDROID | ANDROID_TO_PC
        public Integer railId;
        public String sourceBindingStatus;
        public String observedPath; // DIRECT | INTERCEPTED | UNKNOWN
        public Long rttMicros;
        public String failureCode;
        public String confidence;

        public RoutingDirectionResult() {
        }
    }

    public static class RoutingDiagnosticReport {
        public Long networkEpoch;
        public Long sampledAtEpochMs;
        public String scope; // RFC1918_ONLY
        public String dnsClassification; // PRIVATE | FAKE_IP | PUBLIC | UNKNOWN
        public String observationMode;
        public List<RoutingDirectionResult> directions = new ArrayList<>();
        public String confidence;
        public List<String> evidenceCodes = new ArrayList<>();
        public String status;

        public RoutingDiagnosticReport() {
        }
    }

    public static class ProxyBypassGuidanceCard {
        public String id;
        public Long networkEpoch;
        public String reasonCode;
        public String category; // DNS | UID | FORWARD_NIC | TUN_PRIORITY
        public String titleKey;
        public String detailKey;
        public String requiredTier;
        public Boolean requiresConfirmation;
        public String recommendationId;
        public Boolean available;
        public String unavailableReason;

        public ProxyBypassGuidanceCard() {
        }
    }

    public static class RoutingView {
        public RoutingDiagnosticReport report;
        public List<ProxyBypassGuidanceCard> guidanceCards = new ArrayList<>();

        public RoutingView() {
        }
    }

    // ---- 6. Quick Paths & Engine-Owned Bookmarks ----

    public static class QuickPath {
        public String id;
        public String kind; // HOME_OVERRIDE | DESKTOP | DOWNLOADS | FAVORITE
        public String side; // local | remote
        public String ownerDeviceId;
        public String labelKey;
        public String path;
        public Boolean available;
        public String unavailableReason;

        public QuickPath() {
        }

        public QuickPath copy() {
            QuickPath q = new QuickPath();
            q.id = this.id;
            q.kind = this.kind;
            q.side = this.side;
            q.ownerDeviceId = this.ownerDeviceId;
            q.labelKey = this.labelKey;
            q.path = this.path;
            q.available = this.available;
            q.unavailableReason = this.unavailableReason;
            return q;
        }
    }

    public static class QuickPathsListParams {
        public String side; // local | remote | all

        public QuickPathsListParams() {
        }
    }

    public static class QuickPathsListResult {
        public List<QuickPath> quickPaths = new ArrayList<>();
        public Long snapshotRevision;

        public QuickPathsListResult() {
        }
    }

    public static class BookmarksPutParams {
        public String side; // local | remote
        public String ownerDeviceId;
        public String path;

        public BookmarksPutParams() {
        }
    }

    public static class BookmarksRemoveParams {
        public String id;

        public BookmarksRemoveParams() {
        }
    }

    public static class BookmarksMutationResult {
        public Boolean ok;
        public List<QuickPath> quickPaths = new ArrayList<>();

        public BookmarksMutationResult() {
        }
    }

    public static class FsQuickPathsChangedPayload {
        public String side;
        public List<QuickPath> quickPaths = new ArrayList<>();
        public Long snapshotRevision;

        public FsQuickPathsChangedPayload() {
        }
    }

    // ---- 7. Reconnect Policy, Recovery Hints & Rail Change Events ----

    public static class ReconnectPolicy {
        public Boolean enabled;
        public Boolean trustedPeersOnly;
        public Long initialBackoffMs;
        public Long maxBackoffMs;
        public Double multiplier;
        public Double jitterRatio;
        public Integer maxAttempts;

        public ReconnectPolicy() {
        }

        public ReconnectPolicy copy() {
            ReconnectPolicy p = new ReconnectPolicy();
            p.enabled = this.enabled;
            p.trustedPeersOnly = this.trustedPeersOnly;
            p.initialBackoffMs = this.initialBackoffMs;
            p.maxBackoffMs = this.maxBackoffMs;
            p.multiplier = this.multiplier;
            p.jitterRatio = this.jitterRatio;
            p.maxAttempts = this.maxAttempts;
            return p;
        }
    }

    public static class RecoveryActionHint {
        public String code;
        public String messageKey;
        public String commandMethod;
        public Map<String, String> commandParams;
        public Boolean requiresUserAction;

        public RecoveryActionHint() {
        }
    }

    public static class ReconnectStatus {
        public String phase; // IDLE | WAITING | CONNECTING | EXHAUSTED
        public Integer attempt;
        public Long nextRetryAtEpochMs;
        public Long currentBackoffMs;
        public String lastFailureCode;

        public ReconnectStatus() {
        }

        public ReconnectStatus copy() {
            ReconnectStatus s = new ReconnectStatus();
            s.phase = this.phase;
            s.attempt = this.attempt;
            s.nextRetryAtEpochMs = this.nextRetryAtEpochMs;
            s.currentBackoffMs = this.currentBackoffMs;
            s.lastFailureCode = this.lastFailureCode;
            return s;
        }
    }

    public static class SessionSetReconnectPolicyParams {
        public ReconnectPolicy reconnectPolicy;

        public SessionSetReconnectPolicyParams() {
        }
    }

    public static class SessionSetReconnectPolicyResult {
        public ReconnectPolicy reconnectPolicy;
        public ReconnectStatus reconnectStatus;

        public SessionSetReconnectPolicyResult() {
        }
    }

    public static class SessionReconnectChangedPayload {
        public ReconnectStatus reconnectStatus;
        public RecoveryActionHint recoveryActionHint;
        public Long snapshotRevision;

        public SessionReconnectChangedPayload() {
        }
    }

    public static class RailChangePayload {
        public Integer railId;
        public IpcDtos.RailStatusInfo rail;
        public String reasonCode;
        public Boolean controlSessionAlive;
        public Long snapshotRevision;
        public String sessionId;
        public Long networkEpoch;

        public RailChangePayload() {
        }
    }
}
