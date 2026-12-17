package top.weixiansen574.hybridfilexfer.core.ipc;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Pure Java 8 shared v2 IPC contract engine providing 1:1 behavioral parity across
 * PC ({@code PcEngineRuntime}) and Android ({@code HfxEngineController}).
 *
 * <p>Owns schema negotiation, monotonic snapshot revisions & session/network epochs,
 * bounded 1024-event sanitized diagnostic ring + NDJSON export, CAS-protected policy &
 * deterministic recommendations, idempotent emergency rollback, routing diagnostics,
 * engine-owned quick paths & bookmarks, and fake-clock-testable reconnect metadata.</p>
 */
public class IpcV2ContractEngine {

    public static final int REDACTION_VERSION = 1;

    private static final Pattern SECRET_PAIR_URI = Pattern.compile("hfx://pair\\?[^\\s\"']+");
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(token|secret|pairSecret|ipcToken|password|authorization)\\s*[:=]\\s*[^\\s,;\"']+");

    public static final class ContractException extends Exception {
        public final int code;
        public final JsonObject data;

        public ContractException(int code, String message, JsonObject data) {
            super(message);
            this.code = code;
            this.data = data;
        }
    }

    public interface Clock {
        long currentTimeMillis();
    }

    public interface EventEmitter {
        void emit(String eventName, Object payload);
    }

    public interface AuthReportProvider {
        IpcV2Dtos.AuthPathReport getAuthPathReport();
    }

    public interface RoutingProvider {
        IpcV2Dtos.RoutingView getRoutingView(long networkEpoch, boolean includeGuidanceCards);
    }

    public interface KnownFolderProvider {
        List<IpcV2Dtos.QuickPath> resolveLocalKnownFolders(String ownerDeviceId, String effectiveHomeDir);
    }

    public interface BookmarkStore {
        List<IpcV2Dtos.QuickPath> loadAll();

        void upsert(IpcV2Dtos.QuickPath bookmark);

        boolean removeById(String id);
    }

    public interface RollbackHook {
        String executeRollback(String operationId, String reasonCode);
    }

    private final String engineRole;
    private final String localDeviceId;
    private final List<String> advertisedCapabilities;
    private final EventEmitter eventEmitter;
    private final Object stateLock = new Object();

    private volatile Clock clock = new Clock() {
        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }
    };

    private volatile AuthReportProvider authReportProvider;
    private volatile RoutingProvider routingProvider;
    private volatile KnownFolderProvider knownFolderProvider;
    private volatile BookmarkStore bookmarkStore;
    private volatile RollbackHook rollbackHook;

    private final AtomicLong snapshotRevision = new AtomicLong(1L);
    private final AtomicLong networkEpoch = new AtomicLong(1L);
    private final AtomicLong diagSeq = new AtomicLong(0L);
    private final AtomicLong operationSeq = new AtomicLong(0L);

    private volatile String sessionId;
    private volatile String effectiveHomeDir = "/";
    private volatile Integer primaryRailId;
    private volatile String udcPhysicalSpeed = "UNKNOWN";
    private volatile String degradedReason;
    private volatile String railEditLockedReason = IpcCapabilities.RAIL_EDIT_LOCKED_REASON_V4_5_0;
    private volatile IpcV2Dtos.RecoveryActionHint recoveryActionHint;

    // Bounded 1024-event diagnostic ring
    private final List<IpcV2Dtos.DiagnosticEvent> diagRing = new ArrayList<>();
    private long diagDroppedCount = 0L;
    private long lastDiagAvailableNotifiedSeq = 0L;

    // Policy & recommendations state
    private IpcV2Dtos.TransferPolicyConfig policyConfig;
    private String lastRollbackState = "IDLE";
    private List<IpcV2Dtos.AdvisorRecommendation> injectedRecommendations;

    // Quick paths & bookmarks state
    private final Map<String, IpcV2Dtos.QuickPath> bookmarksById = new LinkedHashMap<>();
    private volatile boolean peerQuickPathsSupported = false;
    private volatile String connectedPeerDeviceId;
    private volatile List<IpcV2Dtos.QuickPath> peerQuickPaths = Collections.emptyList();

    // Reconnect state
    private IpcV2Dtos.ReconnectPolicy reconnectPolicy;
    private IpcV2Dtos.ReconnectStatus reconnectStatus;

    public IpcV2ContractEngine(String engineRole,
                               String localDeviceId,
                               List<String> capabilities,
                               EventEmitter eventEmitter) {
        this.engineRole = engineRole != null ? engineRole : "pc";
        this.localDeviceId = (localDeviceId != null && !localDeviceId.trim().isEmpty())
                ? localDeviceId.trim() : "unknown-device";
        List<String> caps = new ArrayList<>();
        if (capabilities != null) {
            for (String c : capabilities) {
                // Hard red line: NEVER advertise rail.hotplug.v1 in v4.5-0 / v4.5-a
                if (c != null && !c.trim().isEmpty() && !IpcCapabilities.RAIL_HOTPLUG_V1.equals(c.trim())) {
                    if (!caps.contains(c.trim())) {
                        caps.add(c.trim());
                    }
                }
            }
        }
        this.advertisedCapabilities = Collections.unmodifiableList(caps);
        this.eventEmitter = eventEmitter;
        this.policyConfig = createDefaultPolicyConfig();
        this.reconnectPolicy = createDefaultReconnectPolicy();
        this.reconnectStatus = createIdleReconnectStatus();
        this.authReportProvider = new AuthReportProvider() {
            @Override
            public IpcV2Dtos.AuthPathReport getAuthPathReport() {
                return createDefaultAuthPathReport();
            }
        };
        this.routingProvider = new RoutingProvider() {
            @Override
            public IpcV2Dtos.RoutingView getRoutingView(long epoch, boolean includeGuidanceCards) {
                return createDefaultRoutingView(epoch, includeGuidanceCards);
            }
        };
        this.knownFolderProvider = new KnownFolderProvider() {
            @Override
            public List<IpcV2Dtos.QuickPath> resolveLocalKnownFolders(String ownerId, String homeDir) {
                return Collections.emptyList();
            }
        };
    }

    public void setClock(Clock clock) {
        if (clock != null) {
            this.clock = clock;
        }
    }

    public void setAuthReportProvider(AuthReportProvider provider) {
        if (provider != null) {
            this.authReportProvider = provider;
        }
    }

    public void setRoutingProvider(RoutingProvider provider) {
        if (provider != null) {
            this.routingProvider = provider;
        }
    }

    public void setKnownFolderProvider(KnownFolderProvider provider) {
        if (provider != null) {
            this.knownFolderProvider = provider;
        }
    }

    public void setBookmarkStore(BookmarkStore store) {
        synchronized (stateLock) {
            this.bookmarkStore = store;
            if (store != null) {
                List<IpcV2Dtos.QuickPath> loaded = store.loadAll();
                if (loaded != null) {
                    for (IpcV2Dtos.QuickPath qp : loaded) {
                        if (qp != null && qp.id != null && !qp.id.trim().isEmpty()) {
                            bookmarksById.put(qp.id, qp.copy());
                        }
                    }
                }
            }
        }
    }

    public void setRollbackHook(RollbackHook hook) {
        this.rollbackHook = hook;
    }

    public void setInjectedRecommendations(List<IpcV2Dtos.AdvisorRecommendation> recommendations) {
        synchronized (stateLock) {
            this.injectedRecommendations = recommendations != null ? new ArrayList<>(recommendations) : null;
        }
    }

    public List<String> getAdvertisedCapabilities() {
        return advertisedCapabilities;
    }

    public boolean hasCapability(String capability) {
        return advertisedCapabilities.contains(capability);
    }

    public long getSnapshotRevision() {
        return snapshotRevision.get();
    }

    public long bumpSnapshotRevision() {
        return snapshotRevision.incrementAndGet();
    }

    public long getNetworkEpoch() {
        return networkEpoch.get();
    }

    public long bumpNetworkEpoch() {
        long next = networkEpoch.incrementAndGet();
        bumpSnapshotRevision();
        return next;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String startNewSession(String connectedPeerId) {
        this.sessionId = "sess-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.connectedPeerDeviceId = connectedPeerId;
        this.degradedReason = null;
        this.primaryRailId = null;
        bumpSnapshotRevision();
        return this.sessionId;
    }

    public void updateConnectedPeerDeviceId(String peerId) {
        if (peerId != null && !peerId.trim().isEmpty()) {
            this.connectedPeerDeviceId = peerId.trim();
        }
    }

    public void clearSession() {
        this.sessionId = null;
        this.connectedPeerDeviceId = null;
        this.peerQuickPathsSupported = false;
        this.peerQuickPaths = Collections.emptyList();
        this.primaryRailId = null;
        this.degradedReason = null;
        bumpSnapshotRevision();
    }

    public void setEffectiveHomeDir(String homeDir) {
        this.effectiveHomeDir = (homeDir != null && !homeDir.trim().isEmpty()) ? homeDir.trim() : "/";
        bumpSnapshotRevision();
    }

    public void setUdcPhysicalSpeed(String speed) {
        this.udcPhysicalSpeed = (speed != null && !speed.trim().isEmpty()) ? speed.trim() : "UNKNOWN";
    }

    public void setDegradedReason(String reason) {
        this.degradedReason = reason;
        bumpSnapshotRevision();
    }

    public void setPrimaryRailId(Integer primaryRailId) {
        this.primaryRailId = primaryRailId;
    }

    public void setRecoveryActionHint(IpcV2Dtos.RecoveryActionHint hint) {
        this.recoveryActionHint = hint;
    }

    public void setPeerQuickPaths(boolean supported, String peerDeviceId, List<IpcV2Dtos.QuickPath> paths) {
        List<IpcV2Dtos.QuickPath> normalized = new ArrayList<>();
        if (supported && paths != null) {
            int limit = Math.min(paths.size(), IpcFrameLimits.MAX_QUICK_PATHS);
            for (int i = 0; i < limit; i++) {
                IpcV2Dtos.QuickPath src = paths.get(i);
                if (src == null) {
                    continue;
                }
                IpcV2Dtos.QuickPath copy = src.copy();
                copy.side = "remote";
                if ((copy.ownerDeviceId == null || copy.ownerDeviceId.trim().isEmpty()) && peerDeviceId != null) {
                    copy.ownerDeviceId = peerDeviceId;
                }
                normalized.add(copy);
            }
        }
        this.peerQuickPathsSupported = supported;
        if (peerDeviceId != null && !peerDeviceId.trim().isEmpty()) {
            this.connectedPeerDeviceId = peerDeviceId.trim();
        }
        this.peerQuickPaths = Collections.unmodifiableList(normalized);
        long rev = bumpSnapshotRevision();
        IpcV2Dtos.FsQuickPathsChangedPayload changed = new IpcV2Dtos.FsQuickPathsChangedPayload();
        changed.side = "remote";
        changed.quickPaths = computeQuickPaths("remote");
        changed.snapshotRevision = rev;
        emit(IpcEvents.FS_QUICK_PATHS_CHANGED, changed);
    }

    public boolean isUsbAdbEnabledByPolicy() {
        synchronized (stateLock) {
            if (policyConfig == null) {
                return true;
            }
            if (Boolean.FALSE.equals(policyConfig.usbAdbEnabled)) {
                return false;
            }
            if (policyConfig.railEnabled != null && Boolean.FALSE.equals(policyConfig.railEnabled.get("USB_ADB"))) {
                return false;
            }
            return true;
        }
    }

    // ---- 1. engine.negotiate ----

    public IpcV2Dtos.IpcNegotiationResult negotiate(IpcV2Dtos.IpcNegotiationRequest req,
                                                    List<String> supportedMethods,
                                                    List<String> supportedEvents) throws ContractException {
        int minVer = (req != null && req.minIpcSchemaVersion != null)
                ? req.minIpcSchemaVersion : IpcCapabilities.SCHEMA_VERSION_V1;
        int maxVer = (req != null && req.maxIpcSchemaVersion != null)
                ? req.maxIpcSchemaVersion : IpcCapabilities.SCHEMA_VERSION_V2;
        if (minVer <= 0 || maxVer < minVer) {
            throw schemaUnsupported("Invalid schema range [" + minVer + ", " + maxVer + "]");
        }
        int chosen = -1;
        for (int i = IpcCapabilities.SUPPORTED_SCHEMA_VERSIONS.size() - 1; i >= 0; i--) {
            int supported = IpcCapabilities.SUPPORTED_SCHEMA_VERSIONS.get(i);
            if (supported >= minVer && supported <= maxVer) {
                chosen = supported;
                break;
            }
        }
        if (chosen < 0) {
            throw schemaUnsupported("Requested schema range [" + minVer + ", " + maxVer + "] is unsupported");
        }

        List<String> negotiatedCaps = new ArrayList<>();
        if (chosen >= IpcCapabilities.SCHEMA_VERSION_V2) {
            if (req != null && req.requestedCapabilities != null && !req.requestedCapabilities.isEmpty()) {
                for (String requested : req.requestedCapabilities) {
                    if (requested != null && advertisedCapabilities.contains(requested)
                            && !negotiatedCaps.contains(requested)) {
                        negotiatedCaps.add(requested);
                    }
                }
            } else {
                negotiatedCaps.addAll(advertisedCapabilities);
            }
        }

        IpcV2Dtos.IpcNegotiationResult result = new IpcV2Dtos.IpcNegotiationResult();
        result.ipcSchemaVersion = chosen;
        result.supportedIpcSchemaVersions = new ArrayList<>(IpcCapabilities.SUPPORTED_SCHEMA_VERSIONS);
        result.capabilities = negotiatedCaps;
        result.supportedMethods = supportedMethods != null
                ? new ArrayList<>(supportedMethods) : new ArrayList<String>();
        result.supportedEvents = supportedEvents != null
                ? new ArrayList<>(supportedEvents) : new ArrayList<String>();
        result.engineRole = this.engineRole;
        return result;
    }

    private static ContractException schemaUnsupported(String message) {
        JsonArray arr = new JsonArray();
        for (Integer v : IpcCapabilities.SUPPORTED_SCHEMA_VERSIONS) {
            arr.add(v);
        }
        JsonObject data = IpcFrameLimits.reasonData(
                IpcFrameLimits.REASON_SCHEMA_UNSUPPORTED,
                "supportedIpcSchemaVersions",
                arr);
        return new ContractException(JsonRpcError.INVALID_PARAMS, message, data);
    }

    // ---- 2. Diagnostic Ring & Sanitized Export ----

    public IpcV2Dtos.DiagnosticEvent recordDiagnosticEvent(String severity,
                                                           String component,
                                                           String code,
                                                           String message,
                                                           Integer railId,
                                                           Long durationMicros,
                                                           Map<String, String> attributes) {
        IpcV2Dtos.DiagnosticEvent ev = new IpcV2Dtos.DiagnosticEvent();
        long seq;
        long dropped;
        boolean notify;
        synchronized (stateLock) {
            seq = diagSeq.incrementAndGet();
            ev.sequence = seq;
            ev.timestampEpochMs = clock.currentTimeMillis();
            ev.durationMicros = durationMicros;
            ev.severity = normalizeSeverity(severity);
            ev.component = component != null ? component : engineRole;
            ev.code = code != null ? code : "EVENT";
            ev.message = sanitizeString(message);
            ev.sessionId = this.sessionId;
            ev.railId = railId;
            ev.networkEpoch = this.networkEpoch.get();
            if (attributes != null && !attributes.isEmpty()) {
                Map<String, String> clean = new LinkedHashMap<>();
                for (Map.Entry<String, String> entry : attributes.entrySet()) {
                    if (entry.getKey() != null) {
                        clean.put(entry.getKey(), sanitizeAttribute(entry.getKey(), entry.getValue()));
                    }
                }
                ev.attributes = clean;
            }
            if (diagRing.size() >= IpcFrameLimits.DIAG_RING_CAPACITY) {
                diagRing.remove(0);
                diagDroppedCount++;
            }
            diagRing.add(ev);
            dropped = diagDroppedCount;
            // Coalesce notifications when bursting; emit on first event or every 16 events or WARN/ERROR
            notify = (lastDiagAvailableNotifiedSeq == 0L)
                    || (seq - lastDiagAvailableNotifiedSeq >= 16L)
                    || "WARN".equals(ev.severity)
                    || "ERROR".equals(ev.severity);
            if (notify) {
                lastDiagAvailableNotifiedSeq = seq;
            }
        }
        if (notify) {
            emit(IpcEvents.DIAG_EVENTS_AVAILABLE, new IpcV2Dtos.DiagEventsAvailablePayload(seq, dropped));
        }
        return ev;
    }

    public IpcV2Dtos.DiagnosticEventsPage getDiagnosticEvents(IpcV2Dtos.DiagnosticEventsQuery query)
            throws ContractException {
        requireCapability(IpcCapabilities.DIAG_EVENTS_V1, IpcMethods.DIAG_GET_EVENTS);
        long afterSeq = (query != null && query.afterSequence != null) ? query.afterSequence : 0L;
        if (afterSeq < 0L) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "afterSequence must be >= 0", IpcFrameLimits.reasonData("INVALID_DIAG_QUERY"));
        }
        int limit = (query != null && query.limit != null) ? query.limit : IpcFrameLimits.DEFAULT_DIAG_LIMIT;
        if (limit <= 0 || limit > IpcFrameLimits.MAX_DIAG_LIMIT) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "limit must be in [1, " + IpcFrameLimits.MAX_DIAG_LIMIT + "]",
                    IpcFrameLimits.reasonData("INVALID_DIAG_QUERY"));
        }
        String sevFilter = null;
        if (query != null && query.severity != null && !query.severity.trim().isEmpty()) {
            IpcV2PolicyValidator.validateSeverityOrNull(query.severity);
            sevFilter = query.severity.trim().toUpperCase();
        }

        IpcV2Dtos.DiagnosticEventsPage page = new IpcV2Dtos.DiagnosticEventsPage();
        synchronized (stateLock) {
            long oldest = diagRing.isEmpty() ? 0L : diagRing.get(0).sequence;
            long nextSeq = afterSeq;
            boolean hasMore = false;
            for (IpcV2Dtos.DiagnosticEvent ev : diagRing) {
                if (ev.sequence <= afterSeq) {
                    continue;
                }
                if (sevFilter != null && !sevFilter.equals(ev.severity)) {
                    continue;
                }
                if (page.events.size() < limit) {
                    page.events.add(ev);
                    nextSeq = ev.sequence;
                } else {
                    hasMore = true;
                    break;
                }
            }
            page.nextSequence = nextSeq;
            page.oldestSequence = oldest;
            page.droppedCount = diagDroppedCount;
            page.hasMore = hasMore;
        }
        return page;
    }

    public IpcV2Dtos.SanitizedDiagnosticExport exportSanitizedDiagnostics(IpcV2Dtos.SanitizedExportParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.DIAG_EVENTS_V1, IpcMethods.DIAG_EXPORT_SANITIZED);
        String fmt = (params != null && params.format != null && !params.format.trim().isEmpty())
                ? params.format.trim().toLowerCase() : "ndjson";
        if (!"ndjson".equals(fmt)) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Only 'ndjson' format is supported for diag.export_sanitized",
                    IpcFrameLimits.reasonData("UNSUPPORTED_EXPORT_FORMAT"));
        }
        IpcV2Dtos.DiagnosticEventsQuery q = new IpcV2Dtos.DiagnosticEventsQuery();
        q.afterSequence = (params != null && params.afterSequence != null) ? params.afterSequence : Long.valueOf(0L);
        q.limit = (params != null && params.limit != null) ? params.limit : IpcFrameLimits.DEFAULT_DIAG_LIMIT;
        IpcV2Dtos.DiagnosticEventsPage page = getDiagnosticEvents(q);

        StringBuilder sb = new StringBuilder();
        int usedBytes = 0;
        long exportedNextSeq = (q.afterSequence != null ? q.afterSequence : 0L);
        boolean truncatedByBudget = false;
        for (IpcV2Dtos.DiagnosticEvent ev : page.events) {
            String line = IpcJson.toJson(ev) + "\n";
            int lineBytes = IpcFrameLimits.utf8ByteLength(line);
            if (usedBytes + lineBytes > IpcFrameLimits.MAX_EXPORT_CONTENT_BYTES) {
                truncatedByBudget = true;
                break;
            }
            sb.append(line);
            usedBytes += lineBytes;
            exportedNextSeq = ev.sequence;
        }

        IpcV2Dtos.SanitizedDiagnosticExport export = new IpcV2Dtos.SanitizedDiagnosticExport();
        export.content = sb.toString();
        export.mimeType = "application/x-ndjson";
        export.nextSequence = exportedNextSeq;
        export.hasMore = Boolean.TRUE.equals(page.hasMore) || truncatedByBudget;
        export.droppedCount = page.droppedCount;
        export.redactionVersion = REDACTION_VERSION;
        return export;
    }

    // ---- 3. Auth Path Report ----

    public IpcV2Dtos.AuthPathReport getAuthPathReport() throws ContractException {
        requireCapability(IpcCapabilities.AUTH_REPORT_V1, IpcMethods.AUTH_GET_PATH_REPORT);
        IpcV2Dtos.AuthPathReport report = authReportProvider.getAuthPathReport();
        if (report == null) {
            report = createDefaultAuthPathReport();
        }
        if (report.derivedTier == null) {
            report.derivedTier = report.effectiveTier;
        }
        if (report.unlockedCapabilities == null && report.capabilities != null) {
            report.unlockedCapabilities = new ArrayList<>(report.capabilities);
        }
        return report;
    }

    // ---- 4. Policy, Recommendations & Emergency Rollback ----

    public IpcV2Dtos.PolicyView getPolicyView() throws ContractException {
        requireCapability(IpcCapabilities.POLICY_V1, IpcMethods.POLICY_GET);
        synchronized (stateLock) {
            return buildPolicyViewLocked();
        }
    }

    public IpcV2Dtos.PolicyMutationResult setPolicy(JsonObject rawParams) throws ContractException {
        requireCapability(IpcCapabilities.POLICY_V1, IpcMethods.POLICY_SET);
        if (rawParams == null || !rawParams.has("patch") || !rawParams.get("patch").isJsonObject()) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "policy.set requires patch object",
                    IpcFrameLimits.reasonData(IpcFrameLimits.REASON_INVALID_POLICY_FIELD));
        }
        Long expectedRevision = null;
        if (rawParams.has("expectedRevision") && !rawParams.get("expectedRevision").isJsonNull()) {
            try {
                expectedRevision = rawParams.get("expectedRevision").getAsLong();
            } catch (Exception e) {
                throw new ContractException(JsonRpcError.INVALID_PARAMS,
                        "expectedRevision must be an integer",
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_INVALID_POLICY_FIELD));
            }
        }
        boolean confirmed = rawParams.has("confirmed") && !rawParams.get("confirmed").isJsonNull()
                && rawParams.get("confirmed").getAsBoolean();

        // Validate patch strictly BEFORE touching state (zero writes on failure)
        IpcV2Dtos.TransferPolicyPatch patch = IpcV2PolicyValidator.validateAndParsePatch(
                rawParams.getAsJsonObject("patch"));

        return applyPolicyPatchInternal(expectedRevision, patch, confirmed, false, "policy.set");
    }

    public IpcV2Dtos.PolicyMutationResult applyRecommendation(IpcV2Dtos.PolicyApplyRecommendationParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.POLICY_V1, IpcMethods.POLICY_APPLY_RECOMMENDATION);
        if (params == null || params.recommendationId == null || params.recommendationId.trim().isEmpty()) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "recommendationId is required",
                    IpcFrameLimits.reasonData(IpcFrameLimits.REASON_RECOMMENDATION_NOT_FOUND));
        }
        IpcV2Dtos.AdvisorRecommendation matched = null;
        synchronized (stateLock) {
            if ("MANUAL_OVERRIDE".equals(policyConfig.mode)) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Policy is locked in MANUAL_OVERRIDE mode",
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_MANUAL_OVERRIDE_LOCKED));
            }
            if (params.expectedRevision != null && !params.expectedRevision.equals(policyConfig.revision)) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Policy revision mismatch: expected=" + params.expectedRevision
                                + ", current=" + policyConfig.revision,
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_STALE_POLICY_REVISION));
            }
            long currentEpoch = networkEpoch.get();
            if (params.expectedNetworkEpoch != null && params.expectedNetworkEpoch.longValue() != currentEpoch) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Network epoch mismatch: expected=" + params.expectedNetworkEpoch
                                + ", current=" + currentEpoch,
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_STALE_NETWORK_EPOCH));
            }
            List<IpcV2Dtos.AdvisorRecommendation> recs = buildRecommendationsLocked(getAuthPathReportSafe());
            for (IpcV2Dtos.AdvisorRecommendation rec : recs) {
                if (params.recommendationId.trim().equals(rec.id)) {
                    matched = rec;
                    break;
                }
            }
        }
        if (matched == null) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Unknown or expired recommendationId: " + params.recommendationId,
                    IpcFrameLimits.reasonData(IpcFrameLimits.REASON_RECOMMENDATION_NOT_FOUND));
        }
        if (Boolean.TRUE.equals(matched.requiresConfirmation) && !Boolean.TRUE.equals(params.confirmed)) {
            throw new ContractException(JsonRpcError.INVALID_STATE,
                    "Explicit user confirmation is required to apply recommendation " + matched.id,
                    IpcFrameLimits.reasonData(IpcFrameLimits.REASON_CONFIRMATION_REQUIRED));
        }
        IpcV2PolicyValidator.validatePatchDto(matched.patch);
        return applyPolicyPatchInternal(
                params.expectedRevision,
                matched.patch,
                Boolean.TRUE.equals(params.confirmed),
                true,
                "policy.apply_recommendation:" + matched.id);
    }

    private IpcV2Dtos.PolicyMutationResult applyPolicyPatchInternal(Long expectedRevision,
                                                                    IpcV2Dtos.TransferPolicyPatch patch,
                                                                    boolean confirmed,
                                                                    boolean fromRecommendation,
                                                                    String sourceTag) throws ContractException {
        IpcV2Dtos.AuthPathReport authReport = getAuthPathReportSafe();
        IpcV2Dtos.PolicyMutationResult result;
        synchronized (stateLock) {
            if (expectedRevision != null && !expectedRevision.equals(policyConfig.revision)) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Stale policy revision: expected=" + expectedRevision + ", actual=" + policyConfig.revision,
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_STALE_POLICY_REVISION));
            }
            boolean enablesHighRisk = Boolean.TRUE.equals(patch.usbRuntimeTuningEnabled)
                    || Boolean.TRUE.equals(patch.wifiRuntimeTuningEnabled)
                    || Boolean.TRUE.equals(patch.proxyCoordinationEnabled);
            if (enablesHighRisk && !confirmed) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Explicit user confirmation required for privileged runtime tuning or proxy coordination",
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_CONFIRMATION_REQUIRED));
            }

            int effectiveRank = IpcV2PolicyValidator.tierRank(authReport.effectiveTier);
            if (patch.requestedTier != null) {
                int reqRank = IpcV2PolicyValidator.tierRank(patch.requestedTier);
                if (effectiveRank >= 0 && reqRank > effectiveRank) {
                    throw new ContractException(JsonRpcError.INVALID_STATE,
                            "Requested tier " + patch.requestedTier
                                    + " exceeds effective authority " + authReport.effectiveTier,
                            IpcFrameLimits.reasonData(IpcFrameLimits.REASON_INSUFFICIENT_TIER));
                }
            }
            if (enablesHighRisk && effectiveRank < 3) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Runtime tuning or proxy coordination requires T3 Root authority (current: "
                                + authReport.effectiveTier + ")",
                        IpcFrameLimits.reasonData(IpcFrameLimits.REASON_INSUFFICIENT_TIER));
            }

            // Apply atomically after all validations passed
            TransferPolicyConfigUpdater.apply(policyConfig, patch);
            policyConfig.revision = Long.valueOf(policyConfig.revision + 1L);
            bumpSnapshotRevision();

            result = new IpcV2Dtos.PolicyMutationResult();
            result.ok = Boolean.TRUE;
            result.policy = buildPolicyViewLocked();
            result.operationId = "op-" + operationSeq.incrementAndGet();
            result.rollbackState = this.lastRollbackState;
        }
        recordDiagnosticEvent("INFO", "policy", "POLICY_UPDATED",
                "Applied " + sourceTag + " -> revision " + result.policy.config.revision,
                null, null, null);
        emit(IpcEvents.POLICY_CHANGED, result);
        return result;
    }

    public IpcV2Dtos.PolicyMutationResult emergencyRollback(IpcV2Dtos.PolicyEmergencyRollbackParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.POLICY_V1, IpcMethods.POLICY_EMERGENCY_ROLLBACK);
        String reason = (params != null && params.reasonCode != null && !params.reasonCode.trim().isEmpty())
                ? params.reasonCode.trim() : "USER_REQUESTED";
        String opId = "rb-" + operationSeq.incrementAndGet();
        String rollbackOutcome = "COMPLETE";
        RollbackHook hook = this.rollbackHook;
        if (hook != null) {
            String hookState = hook.executeRollback(opId, reason);
            if (hookState != null && !hookState.trim().isEmpty()) {
                rollbackOutcome = hookState.trim().toUpperCase();
            }
        }

        IpcV2Dtos.PolicyMutationResult result;
        synchronized (stateLock) {
            boolean mutated = false;
            if (Boolean.TRUE.equals(policyConfig.usbRuntimeTuningEnabled)) {
                policyConfig.usbRuntimeTuningEnabled = Boolean.FALSE;
                mutated = true;
            }
            if (Boolean.TRUE.equals(policyConfig.wifiRuntimeTuningEnabled)) {
                policyConfig.wifiRuntimeTuningEnabled = Boolean.FALSE;
                mutated = true;
            }
            if (Boolean.TRUE.equals(policyConfig.proxyCoordinationEnabled)) {
                policyConfig.proxyCoordinationEnabled = Boolean.FALSE;
                mutated = true;
            }
            if (!"AUTO".equals(policyConfig.mode)) {
                policyConfig.mode = "AUTO";
                mutated = true;
            }
            if (mutated) {
                policyConfig.revision = Long.valueOf(policyConfig.revision + 1L);
            }
            this.lastRollbackState = rollbackOutcome;
            bumpSnapshotRevision();

            result = new IpcV2Dtos.PolicyMutationResult();
            result.ok = !"FAILED".equals(rollbackOutcome);
            result.policy = buildPolicyViewLocked();
            result.operationId = opId;
            result.rollbackState = rollbackOutcome;
        }
        recordDiagnosticEvent("WARN", "policy", "POLICY_EMERGENCY_ROLLBACK",
                "Emergency rollback (" + reason + ") state=" + rollbackOutcome, null, null, null);
        if (!"PENDING".equals(rollbackOutcome)) {
            emit(IpcEvents.POLICY_ROLLBACK_COMPLETED, result);
        }
        return result;
    }

    /**
     * Completes an asynchronous rollback that initially returned {@code PENDING}.
     */
    public IpcV2Dtos.PolicyMutationResult completePendingRollback(String operationId, String finalState) {
        String normalized = (finalState != null && !finalState.trim().isEmpty())
                ? finalState.trim().toUpperCase() : "COMPLETE";
        IpcV2Dtos.PolicyMutationResult result;
        synchronized (stateLock) {
            this.lastRollbackState = normalized;
            bumpSnapshotRevision();
            result = new IpcV2Dtos.PolicyMutationResult();
            result.ok = "COMPLETE".equals(normalized);
            result.policy = buildPolicyViewLocked();
            result.operationId = operationId;
            result.rollbackState = normalized;
        }
        emit(IpcEvents.POLICY_ROLLBACK_COMPLETED, result);
        return result;
    }

    // ---- 5. Routing Diagnostics & Guidance Cards ----

    public IpcV2Dtos.RoutingView getRoutingDiagnostics() throws ContractException {
        requireCapability(IpcCapabilities.ROUTING_DIAGNOSTICS_V1, IpcMethods.ROUTING_GET_DIAGNOSTICS);
        boolean includeGuidance = hasCapability(IpcCapabilities.ROUTING_GUIDANCE_V1);
        IpcV2Dtos.RoutingView view = routingProvider.getRoutingView(networkEpoch.get(), includeGuidance);
        if (view == null) {
            view = createDefaultRoutingView(networkEpoch.get(), includeGuidance);
        }
        if (!includeGuidance && view.guidanceCards != null) {
            view.guidanceCards = new ArrayList<>();
        }
        return view;
    }

    public void notifyRoutingDiagnosticsUpdated() {
        if (!hasCapability(IpcCapabilities.ROUTING_DIAGNOSTICS_V1)) {
            return;
        }
        bumpNetworkEpoch();
        IpcV2Dtos.RoutingView view = routingProvider.getRoutingView(
                networkEpoch.get(), hasCapability(IpcCapabilities.ROUTING_GUIDANCE_V1));
        emit(IpcEvents.ROUTING_DIAGNOSTICS_UPDATED, view);
    }

    // ---- 6. Quick Paths & Engine-Owned Bookmarks ----

    public IpcV2Dtos.QuickPathsListResult listQuickPaths(IpcV2Dtos.QuickPathsListParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.FS_QUICK_PATHS_V1, IpcMethods.FS_QUICK_PATHS_LIST);
        String side = (params != null && params.side != null && !params.side.trim().isEmpty())
                ? params.side.trim().toLowerCase() : "all";
        if (!"local".equals(side) && !"remote".equals(side) && !"all".equals(side)) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Unsupported quick path side: " + side,
                    IpcFrameLimits.reasonData("INVALID_SIDE"));
        }
        IpcV2Dtos.QuickPathsListResult res = new IpcV2Dtos.QuickPathsListResult();
        res.quickPaths = computeQuickPaths(side);
        res.snapshotRevision = snapshotRevision.get();
        return res;
    }

    public IpcV2Dtos.BookmarksMutationResult putBookmark(IpcV2Dtos.BookmarksPutParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.FS_BOOKMARKS_V1, IpcMethods.FS_BOOKMARKS_PUT);
        if (params == null || params.path == null || params.path.trim().isEmpty()) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Bookmark path is required",
                    IpcFrameLimits.reasonData("INVALID_BOOKMARK"));
        }
        String side = (params.side != null && !params.side.trim().isEmpty())
                ? params.side.trim().toLowerCase() : "local";
        if (!"local".equals(side) && !"remote".equals(side)) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Bookmark side must be 'local' or 'remote'",
                    IpcFrameLimits.reasonData("INVALID_BOOKMARK"));
        }
        String normalizedPath = params.path.trim();
        String ownerId = (params.ownerDeviceId != null && !params.ownerDeviceId.trim().isEmpty())
                ? params.ownerDeviceId.trim()
                : ("remote".equals(side) && connectedPeerDeviceId != null ? connectedPeerDeviceId : localDeviceId);
        String id = stableBookmarkId(side, ownerId, normalizedPath);

        IpcV2Dtos.QuickPath qp = new IpcV2Dtos.QuickPath();
        qp.id = id;
        qp.kind = "FAVORITE";
        qp.side = side;
        qp.ownerDeviceId = ownerId;
        qp.labelKey = extractLabel(normalizedPath);
        qp.path = normalizedPath;
        qp.available = Boolean.TRUE;

        long rev;
        List<IpcV2Dtos.QuickPath> sidePaths;
        synchronized (stateLock) {
            if (bookmarksById.size() >= IpcFrameLimits.MAX_QUICK_PATHS && !bookmarksById.containsKey(id)) {
                throw new ContractException(JsonRpcError.INVALID_STATE,
                        "Maximum bookmark catalog size exceeded",
                        IpcFrameLimits.reasonData("BOOKMARK_LIMIT_EXCEEDED"));
            }
            bookmarksById.put(id, qp);
            if (bookmarkStore != null) {
                bookmarkStore.upsert(qp.copy());
            }
            rev = bumpSnapshotRevision();
            sidePaths = computeQuickPaths(side);
        }

        IpcV2Dtos.FsQuickPathsChangedPayload ev = new IpcV2Dtos.FsQuickPathsChangedPayload();
        ev.side = side;
        ev.quickPaths = sidePaths;
        ev.snapshotRevision = rev;
        emit(IpcEvents.FS_QUICK_PATHS_CHANGED, ev);

        IpcV2Dtos.BookmarksMutationResult result = new IpcV2Dtos.BookmarksMutationResult();
        result.ok = Boolean.TRUE;
        result.quickPaths = sidePaths;
        return result;
    }

    public IpcV2Dtos.BookmarksMutationResult removeBookmark(IpcV2Dtos.BookmarksRemoveParams params)
            throws ContractException {
        requireCapability(IpcCapabilities.FS_BOOKMARKS_V1, IpcMethods.FS_BOOKMARKS_REMOVE);
        if (params == null || params.id == null || params.id.trim().isEmpty()) {
            throw new ContractException(JsonRpcError.INVALID_PARAMS,
                    "Bookmark id is required",
                    IpcFrameLimits.reasonData("INVALID_BOOKMARK"));
        }
        String id = params.id.trim();
        String affectedSide = "local";
        boolean removed;
        long rev;
        List<IpcV2Dtos.QuickPath> sidePaths;
        synchronized (stateLock) {
            IpcV2Dtos.QuickPath existing = bookmarksById.remove(id);
            removed = (existing != null);
            if (existing != null && existing.side != null) {
                affectedSide = existing.side;
            }
            if (bookmarkStore != null) {
                boolean storeRemoved = bookmarkStore.removeById(id);
                removed = removed || storeRemoved;
            }
            rev = bumpSnapshotRevision();
            sidePaths = computeQuickPaths(affectedSide);
        }

        if (removed) {
            IpcV2Dtos.FsQuickPathsChangedPayload ev = new IpcV2Dtos.FsQuickPathsChangedPayload();
            ev.side = affectedSide;
            ev.quickPaths = sidePaths;
            ev.snapshotRevision = rev;
            emit(IpcEvents.FS_QUICK_PATHS_CHANGED, ev);
        }

        IpcV2Dtos.BookmarksMutationResult result = new IpcV2Dtos.BookmarksMutationResult();
        // Idempotent remove returns ok=true with current quickPaths
        result.ok = Boolean.TRUE;
        result.quickPaths = sidePaths;
        return result;
    }

    public List<IpcV2Dtos.QuickPath> computeLocalQuickPathsForPeerExport() {
        List<IpcV2Dtos.QuickPath> local = computeQuickPaths("local");
        List<IpcV2Dtos.QuickPath> out = new ArrayList<>(Math.min(local.size(), IpcFrameLimits.MAX_QUICK_PATHS));
        for (int i = 0; i < local.size() && i < IpcFrameLimits.MAX_QUICK_PATHS; i++) {
            out.add(local.get(i).copy());
        }
        return out;
    }

    public List<IpcV2Dtos.QuickPath> computeQuickPaths(String sideFilter) {
        List<IpcV2Dtos.QuickPath> collected = new ArrayList<>();
        boolean includeLocal = "all".equals(sideFilter) || "local".equals(sideFilter);
        boolean includeRemote = "all".equals(sideFilter) || "remote".equals(sideFilter);

        if (includeLocal) {
            List<IpcV2Dtos.QuickPath> known = knownFolderProvider.resolveLocalKnownFolders(
                    localDeviceId, effectiveHomeDir);
            if (known != null) {
                for (IpcV2Dtos.QuickPath kp : known) {
                    if (kp != null) {
                        collected.add(kp.copy());
                    }
                }
            }
        }
        if (includeRemote) {
            if (peerQuickPathsSupported && !peerQuickPaths.isEmpty()) {
                for (IpcV2Dtos.QuickPath rp : peerQuickPaths) {
                    collected.add(rp.copy());
                }
            } else if (!peerQuickPathsSupported && connectedPeerDeviceId != null) {
                IpcV2Dtos.QuickPath unavail = new IpcV2Dtos.QuickPath();
                unavail.id = "remote:peer_quick_paths_unavailable";
                unavail.kind = "HOME_OVERRIDE";
                unavail.side = "remote";
                unavail.ownerDeviceId = connectedPeerDeviceId;
                unavail.labelKey = "quick_path.remote_home";
                unavail.path = "/";
                unavail.available = Boolean.FALSE;
                unavail.unavailableReason = "PEER_CAPABILITY_ABSENT";
                collected.add(unavail);
            }
        }
        synchronized (stateLock) {
            for (IpcV2Dtos.QuickPath bm : bookmarksById.values()) {
                if ("all".equals(sideFilter) || sideFilter.equals(bm.side)) {
                    collected.add(bm.copy());
                }
            }
        }

        Collections.sort(collected, new Comparator<IpcV2Dtos.QuickPath>() {
            @Override
            public int compare(IpcV2Dtos.QuickPath a, IpcV2Dtos.QuickPath b) {
                int s = sideOrder(a.side) - sideOrder(b.side);
                if (s != 0) {
                    return s;
                }
                int k = kindOrder(a.kind) - kindOrder(b.kind);
                if (k != 0) {
                    return k;
                }
                String ia = a.id != null ? a.id : "";
                String ib = b.id != null ? b.id : "";
                return ia.compareTo(ib);
            }
        });
        return collected;
    }

    // ---- 7. Reconnect Policy & Deterministic Backoff ----

    public IpcV2Dtos.SessionSetReconnectPolicyResult setReconnectPolicy(
            IpcV2Dtos.SessionSetReconnectPolicyParams params) throws ContractException {
        requireCapability(IpcCapabilities.SESSION_RECONNECT_V1, IpcMethods.SESSION_SET_RECONNECT_POLICY);
        IpcV2Dtos.ReconnectPolicy validated = IpcV2PolicyValidator.validateAndNormalizeReconnectPolicy(
                params != null ? params.reconnectPolicy : null);
        IpcV2Dtos.ReconnectStatus statusSnapshot;
        long rev;
        synchronized (stateLock) {
            this.reconnectPolicy = validated;
            if (!Boolean.TRUE.equals(validated.enabled)) {
                this.reconnectStatus = createIdleReconnectStatus();
            }
            statusSnapshot = this.reconnectStatus.copy();
            rev = bumpSnapshotRevision();
        }
        IpcV2Dtos.SessionReconnectChangedPayload ev = new IpcV2Dtos.SessionReconnectChangedPayload();
        ev.reconnectStatus = statusSnapshot;
        ev.recoveryActionHint = this.recoveryActionHint;
        ev.snapshotRevision = rev;
        emit(IpcEvents.SESSION_RECONNECT_CHANGED, ev);

        IpcV2Dtos.SessionSetReconnectPolicyResult res = new IpcV2Dtos.SessionSetReconnectPolicyResult();
        res.reconnectPolicy = validated.copy();
        res.reconnectStatus = statusSnapshot;
        return res;
    }

    public IpcV2Dtos.ReconnectStatus recordReconnectBackoff(String failureCode) {
        IpcV2Dtos.ReconnectStatus statusSnapshot;
        long rev;
        synchronized (stateLock) {
            if (!Boolean.TRUE.equals(reconnectPolicy.enabled)) {
                return reconnectStatus.copy();
            }
            int nextAttempt = (reconnectStatus.attempt != null ? reconnectStatus.attempt : 0) + 1;
            int maxAttempts = reconnectPolicy.maxAttempts != null ? reconnectPolicy.maxAttempts : 0;
            if (maxAttempts > 0 && nextAttempt > maxAttempts) {
                reconnectStatus.phase = "EXHAUSTED";
                reconnectStatus.attempt = maxAttempts;
                reconnectStatus.nextRetryAtEpochMs = null;
                reconnectStatus.currentBackoffMs = null;
                reconnectStatus.lastFailureCode = failureCode;
            } else {
                long base = reconnectPolicy.initialBackoffMs != null ? reconnectPolicy.initialBackoffMs : 1000L;
                long cap = reconnectPolicy.maxBackoffMs != null ? reconnectPolicy.maxBackoffMs : 30000L;
                double mult = reconnectPolicy.multiplier != null ? reconnectPolicy.multiplier : 2.0d;
                double scaled = base * Math.pow(mult, Math.max(0, nextAttempt - 1));
                long backoff = Math.min(cap, Math.max(base, Math.round(scaled)));
                reconnectStatus.phase = "WAITING";
                reconnectStatus.attempt = nextAttempt;
                reconnectStatus.currentBackoffMs = backoff;
                reconnectStatus.nextRetryAtEpochMs = clock.currentTimeMillis() + backoff;
                reconnectStatus.lastFailureCode = failureCode;
            }
            statusSnapshot = reconnectStatus.copy();
            rev = bumpSnapshotRevision();
        }
        IpcV2Dtos.SessionReconnectChangedPayload ev = new IpcV2Dtos.SessionReconnectChangedPayload();
        ev.reconnectStatus = statusSnapshot;
        ev.recoveryActionHint = this.recoveryActionHint;
        ev.snapshotRevision = rev;
        emit(IpcEvents.SESSION_RECONNECT_CHANGED, ev);
        return statusSnapshot;
    }

    public void resetReconnectStatus(String lastFailureCode) {
        IpcV2Dtos.ReconnectStatus statusSnapshot;
        boolean changed;
        long rev;
        synchronized (stateLock) {
            changed = !"IDLE".equals(reconnectStatus.phase) || (reconnectStatus.attempt != null && reconnectStatus.attempt > 0);
            reconnectStatus = createIdleReconnectStatus();
            reconnectStatus.lastFailureCode = lastFailureCode;
            statusSnapshot = reconnectStatus.copy();
            rev = bumpSnapshotRevision();
        }
        if (changed) {
            IpcV2Dtos.SessionReconnectChangedPayload ev = new IpcV2Dtos.SessionReconnectChangedPayload();
            ev.reconnectStatus = statusSnapshot;
            ev.recoveryActionHint = this.recoveryActionHint;
            ev.snapshotRevision = rev;
            emit(IpcEvents.SESSION_RECONNECT_CHANGED, ev);
        }
    }

    // ---- 8. Snapshot Enrichment ----

    public void populateSnapshotV2Fields(IpcDtos.EngineSnapshot snap) {
        if (snap == null) {
            return;
        }
        snap.ipcSchemaVersion = IpcCapabilities.SCHEMA_VERSION_V2;
        snap.capabilities = new ArrayList<>(advertisedCapabilities);
        snap.snapshotRevision = snapshotRevision.get();
        snap.sessionId = this.sessionId;
        snap.networkEpoch = networkEpoch.get();
        snap.quickPaths = computeQuickPaths("all");
        synchronized (stateLock) {
            snap.reconnectPolicy = this.reconnectPolicy.copy();
            snap.reconnectStatus = this.reconnectStatus.copy();
            IpcV2Dtos.PolicyView policyView = buildPolicyViewLocked();
            snap.authPathReport = policyView.authPathReport;
            snap.effectivePolicyReport = policyView.effectivePolicyReport;
            snap.advisorRecommendations = policyView.recommendations;
        }
        snap.recoveryActionHint = this.recoveryActionHint;
        snap.primaryRailId = this.primaryRailId;
        snap.udcPhysicalSpeed = this.udcPhysicalSpeed;
        snap.degradedReason = this.degradedReason;
        snap.railEditLockedReason = this.railEditLockedReason;
        IpcV2Dtos.RoutingView routingView = routingProvider.getRoutingView(
                networkEpoch.get(), hasCapability(IpcCapabilities.ROUTING_GUIDANCE_V1));
        if (routingView != null) {
            snap.routingDiagnosticReport = routingView.report;
            snap.proxyBypassGuidanceCards = hasCapability(IpcCapabilities.ROUTING_GUIDANCE_V1)
                    ? routingView.guidanceCards : new ArrayList<IpcV2Dtos.ProxyBypassGuidanceCard>();
        }
    }

    public IpcV2Dtos.RailChangePayload buildRailChangePayload(int railId,
                                                              IpcDtos.RailStatusInfo rail,
                                                              String reasonCode,
                                                              boolean controlSessionAlive) {
        IpcV2Dtos.RailChangePayload payload = new IpcV2Dtos.RailChangePayload();
        payload.railId = railId;
        payload.rail = rail;
        payload.reasonCode = reasonCode;
        payload.controlSessionAlive = controlSessionAlive;
        payload.snapshotRevision = bumpSnapshotRevision();
        payload.sessionId = this.sessionId;
        payload.networkEpoch = networkEpoch.get();
        return payload;
    }

    // ---- Internal Helpers ----

    private IpcV2Dtos.PolicyView buildPolicyViewLocked() {
        IpcV2Dtos.AuthPathReport auth = getAuthPathReportSafe();
        IpcV2Dtos.TransferPolicyConfig requested = policyConfig.copy();
        IpcV2Dtos.TransferPolicyConfig effective = policyConfig.copy();
        List<IpcV2Dtos.PolicyDecision> decisions = new ArrayList<>();

        int effectiveTierRank = IpcV2PolicyValidator.tierRank(auth.effectiveTier);
        int requestedTierRank = IpcV2PolicyValidator.tierRank(requested.requestedTier);
        if (effectiveTierRank >= 0 && requestedTierRank > effectiveTierRank) {
            effective.requestedTier = auth.effectiveTier;
            decisions.add(new IpcV2Dtos.PolicyDecision(
                    "requestedTier",
                    requested.requestedTier,
                    auth.effectiveTier,
                    IpcFrameLimits.REASON_INSUFFICIENT_TIER,
                    requested.requestedTier));
        }

        if (Boolean.TRUE.equals(effective.usbRuntimeTuningEnabled) && effectiveTierRank < 3) {
            effective.usbRuntimeTuningEnabled = Boolean.FALSE;
            decisions.add(new IpcV2Dtos.PolicyDecision(
                    "usbRuntimeTuningEnabled", "true", "false",
                    IpcFrameLimits.REASON_INSUFFICIENT_TIER, "T3"));
        }
        if (Boolean.TRUE.equals(effective.wifiRuntimeTuningEnabled) && effectiveTierRank < 3) {
            effective.wifiRuntimeTuningEnabled = Boolean.FALSE;
            decisions.add(new IpcV2Dtos.PolicyDecision(
                    "wifiRuntimeTuningEnabled", "true", "false",
                    IpcFrameLimits.REASON_INSUFFICIENT_TIER, "T3"));
        }
        if (Boolean.TRUE.equals(effective.proxyCoordinationEnabled) && effectiveTierRank < 3) {
            effective.proxyCoordinationEnabled = Boolean.FALSE;
            decisions.add(new IpcV2Dtos.PolicyDecision(
                    "proxyCoordinationEnabled", "true", "false",
                    IpcFrameLimits.REASON_INSUFFICIENT_TIER, "T3"));
        }

        // AUTO-mode USB_ADB vs NCM mutual exclusion disclosure (white-box)
        if ("AUTO".equals(effective.mode)
                && Boolean.TRUE.equals(effective.ncmEnabled)
                && Boolean.TRUE.equals(effective.usbAdbEnabled)
                && effective.railEnabled != null
                && Boolean.TRUE.equals(effective.railEnabled.get("USB_NCM"))) {
            effective.usbAdbEnabled = Boolean.FALSE;
            decisions.add(new IpcV2Dtos.PolicyDecision(
                    "usbAdbEnabled", "true", "false", "USB_NCM_MUTUAL_EXCLUSION", "T0"));
        }

        IpcV2Dtos.EffectivePolicyReport effReport = new IpcV2Dtos.EffectivePolicyReport();
        effReport.requestedRevision = requested.revision;
        effReport.effectiveRevision = requested.revision;
        effReport.effectiveConfig = effective;
        effReport.decisions = decisions;
        effReport.rollbackState = this.lastRollbackState;

        IpcV2Dtos.PolicyView view = new IpcV2Dtos.PolicyView();
        view.config = requested;
        view.effectivePolicyReport = effReport;
        view.authPathReport = auth;
        view.recommendations = buildRecommendationsLocked(auth);
        return view;
    }

    private List<IpcV2Dtos.AdvisorRecommendation> buildRecommendationsLocked(IpcV2Dtos.AuthPathReport auth) {
        if (injectedRecommendations != null) {
            return new ArrayList<>(injectedRecommendations);
        }
        List<IpcV2Dtos.AdvisorRecommendation> recs = new ArrayList<>();
        if (!"MANUAL_OVERRIDE".equals(policyConfig.mode) && "FIXED".equals(policyConfig.socketBufferMode)) {
            IpcV2Dtos.AdvisorRecommendation rec = new IpcV2Dtos.AdvisorRecommendation();
            rec.id = "rec-socket-buffer-auto";
            rec.basedOnPolicyRevision = policyConfig.revision;
            rec.basedOnNetworkEpoch = networkEpoch.get();
            rec.reasonCode = "SOCKET_BUFFER_AUTO_TUNING";
            rec.titleKey = "advisor.socket_buffer_auto.title";
            rec.detailKey = "advisor.socket_buffer_auto.detail";
            rec.riskLevel = "LOW";
            rec.requiresConfirmation = Boolean.FALSE;
            IpcV2Dtos.TransferPolicyPatch p = new IpcV2Dtos.TransferPolicyPatch();
            p.socketBufferMode = "AUTO";
            rec.patch = p;
            rec.expectedBenefitKey = "advisor.socket_buffer_auto.benefit";
            recs.add(rec);
        }
        return recs;
    }

    private IpcV2Dtos.AuthPathReport getAuthPathReportSafe() {
        IpcV2Dtos.AuthPathReport report = authReportProvider.getAuthPathReport();
        if (report == null) {
            return createDefaultAuthPathReport();
        }
        if (report.derivedTier == null) {
            report.derivedTier = report.effectiveTier;
        }
        return report;
    }

    private void requireCapability(String capability, String methodName) throws ContractException {
        if (!hasCapability(capability)) {
            throw new ContractException(
                    JsonRpcError.METHOD_NOT_FOUND,
                    "Capability " + capability + " is not supported on this engine for method " + methodName,
                    IpcFrameLimits.reasonData(IpcFrameLimits.REASON_UNSUPPORTED_CAPABILITY));
        }
    }

    private void emit(String eventName, Object payload) {
        if (eventEmitter != null) {
            eventEmitter.emit(eventName, payload);
        }
    }

    private static IpcV2Dtos.TransferPolicyConfig createDefaultPolicyConfig() {
        IpcV2Dtos.TransferPolicyConfig c = new IpcV2Dtos.TransferPolicyConfig();
        c.revision = 1L;
        c.mode = "AUTO";
        c.requestedTier = "T0";
        c.railEnabled = new LinkedHashMap<>();
        c.usbAdbEnabled = Boolean.TRUE;
        c.ncmEnabled = Boolean.TRUE;
        c.usbRuntimeTuningEnabled = Boolean.FALSE;
        c.wifiRuntimeTuningEnabled = Boolean.FALSE;
        c.proxyCoordinationEnabled = Boolean.FALSE;
        c.socketBufferMode = "AUTO";
        c.socketReceiveBufferBytes = null;
        c.socketSendBufferBytes = null;
        c.schedulingMode = "AUTO";
        return c;
    }

    private static IpcV2Dtos.ReconnectPolicy createDefaultReconnectPolicy() {
        IpcV2Dtos.ReconnectPolicy p = new IpcV2Dtos.ReconnectPolicy();
        p.enabled = Boolean.FALSE;
        p.trustedPeersOnly = Boolean.TRUE;
        p.initialBackoffMs = 1000L;
        p.maxBackoffMs = 30000L;
        p.multiplier = 2.0d;
        p.jitterRatio = 0.1d;
        p.maxAttempts = 5;
        return p;
    }

    private static IpcV2Dtos.ReconnectStatus createIdleReconnectStatus() {
        IpcV2Dtos.ReconnectStatus s = new IpcV2Dtos.ReconnectStatus();
        s.phase = "IDLE";
        s.attempt = 0;
        s.nextRetryAtEpochMs = null;
        s.currentBackoffMs = null;
        s.lastFailureCode = null;
        return s;
    }

    private IpcV2Dtos.AuthPathReport createDefaultAuthPathReport() {
        IpcV2Dtos.AuthPathReport r = new IpcV2Dtos.AuthPathReport();
        r.requestedTier = "T0";
        r.effectiveTier = "T0";
        r.derivedTier = "T0";
        r.providerId = "standard-unprivileged";
        r.status = "READY";
        r.capabilities = Collections.singletonList("APP_STORAGE_IO");
        r.unlockedCapabilities = Collections.singletonList("APP_STORAGE_IO");
        r.channels = new ArrayList<>();
        r.failureCode = null;
        r.elapsedMs = 0L;
        r.requiresUserAction = Boolean.FALSE;
        return r;
    }

    private IpcV2Dtos.RoutingView createDefaultRoutingView(long epoch, boolean includeGuidanceCards) {
        IpcV2Dtos.RoutingDiagnosticReport rep = new IpcV2Dtos.RoutingDiagnosticReport();
        rep.networkEpoch = epoch;
        rep.sampledAtEpochMs = clock.currentTimeMillis();
        rep.scope = "RFC1918_ONLY";
        rep.dnsClassification = "UNKNOWN";
        rep.observationMode = "HEURISTIC_ONLY";
        rep.directions = new ArrayList<>();
        rep.confidence = "UNKNOWN";
        rep.evidenceCodes = Collections.singletonList("NO_LIVE_PROBE_EXECUTED");
        rep.status = "UNKNOWN";

        IpcV2Dtos.RoutingView view = new IpcV2Dtos.RoutingView();
        view.report = rep;
        view.guidanceCards = includeGuidanceCards
                ? new ArrayList<IpcV2Dtos.ProxyBypassGuidanceCard>()
                : new ArrayList<IpcV2Dtos.ProxyBypassGuidanceCard>();
        return view;
    }

    private static String normalizeSeverity(String sev) {
        if (sev == null || sev.trim().isEmpty()) {
            return "INFO";
        }
        String u = sev.trim().toUpperCase();
        if ("DEBUG".equals(u) || "INFO".equals(u) || "WARN".equals(u) || "ERROR".equals(u)) {
            return u;
        }
        return "INFO";
    }

    public static String sanitizeString(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = SECRET_PAIR_URI.matcher(raw).replaceAll("hfx://pair?[REDACTED]");
        cleaned = SECRET_KV.matcher(cleaned).replaceAll("$1=[REDACTED]");
        if (cleaned.length() > 1024) {
            cleaned = cleaned.substring(0, 1024) + "...";
        }
        return cleaned;
    }

    private static String sanitizeAttribute(String key, String value) {
        String lowerKey = key.toLowerCase();
        if (lowerKey.contains("token") || lowerKey.contains("secret") || lowerKey.contains("uri")
                || lowerKey.contains("key") || lowerKey.contains("password")) {
            return "[REDACTED]";
        }
        return sanitizeString(value);
    }

    public static String stableBookmarkId(String side, String ownerDeviceId, String path) {
        String seed = side + "|" + (ownerDeviceId != null ? ownerDeviceId : "") + "|" + path;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(seed.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("fav-");
            for (int i = 0; i < 8; i++) {
                int v = digest[i] & 0xFF;
                if (v < 16) {
                    hex.append('0');
                }
                hex.append(Integer.toHexString(v));
            }
            return hex.toString();
        } catch (Exception e) {
            return "fav-" + Integer.toHexString(seed.hashCode());
        }
    }

    private static String extractLabel(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "/";
        }
        String trimmed = path;
        while (trimmed.length() > 1 && (trimmed.endsWith("/") || trimmed.endsWith("\\"))) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int idx = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        return idx >= 0 && idx < trimmed.length() - 1 ? trimmed.substring(idx + 1) : trimmed;
    }

    private static int sideOrder(String side) {
        if ("local".equals(side)) {
            return 0;
        }
        if ("remote".equals(side)) {
            return 1;
        }
        return 2;
    }

    private static int kindOrder(String kind) {
        if ("HOME_OVERRIDE".equals(kind)) {
            return 0;
        }
        if ("DESKTOP".equals(kind)) {
            return 1;
        }
        if ("DOWNLOADS".equals(kind)) {
            return 2;
        }
        if ("FAVORITE".equals(kind)) {
            return 3;
        }
        return 4;
    }

    private static final class TransferPolicyConfigUpdater {
        static void apply(IpcV2Dtos.TransferPolicyConfig target, IpcV2Dtos.TransferPolicyPatch patch) {
            if (patch.mode != null) {
                target.mode = patch.mode;
            }
            if (patch.requestedTier != null) {
                target.requestedTier = patch.requestedTier;
            }
            if (patch.railEnabled != null) {
                if (target.railEnabled == null) {
                    target.railEnabled = new LinkedHashMap<>();
                }
                target.railEnabled.putAll(patch.railEnabled);
            }
            if (patch.usbAdbEnabled != null) {
                target.usbAdbEnabled = patch.usbAdbEnabled;
            }
            if (patch.ncmEnabled != null) {
                target.ncmEnabled = patch.ncmEnabled;
            }
            if (patch.usbRuntimeTuningEnabled != null) {
                target.usbRuntimeTuningEnabled = patch.usbRuntimeTuningEnabled;
            }
            if (patch.wifiRuntimeTuningEnabled != null) {
                target.wifiRuntimeTuningEnabled = patch.wifiRuntimeTuningEnabled;
            }
            if (patch.proxyCoordinationEnabled != null) {
                target.proxyCoordinationEnabled = patch.proxyCoordinationEnabled;
            }
            if (patch.socketBufferMode != null) {
                target.socketBufferMode = patch.socketBufferMode;
                if ("AUTO".equals(patch.socketBufferMode)) {
                    target.socketReceiveBufferBytes = null;
                    target.socketSendBufferBytes = null;
                }
            }
            if (patch.socketReceiveBufferBytes != null) {
                target.socketReceiveBufferBytes = patch.socketReceiveBufferBytes;
            }
            if (patch.socketSendBufferBytes != null) {
                target.socketSendBufferBytes = patch.socketSendBufferBytes;
            }
            if (patch.schedulingMode != null) {
                target.schedulingMode = patch.schedulingMode;
            }
        }
    }
}
