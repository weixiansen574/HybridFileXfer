package top.weixiansen574.hybridfilexfer.core.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Strict validators for v2 IPC command inputs.
 *
 * <p>Unknown-field tolerance applies only to read projections; mutating policy commands MUST
 * reject unknown keys or invalid null clears before performing any write.</p>
 */
public final class IpcV2PolicyValidator {

    public static final int MIN_SOCKET_BUFFER_BYTES = 4096;
    public static final int MAX_SOCKET_BUFFER_BYTES = 64 * 1024 * 1024;

    private static final Set<String> ALLOWED_PATCH_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "mode",
            "requestedTier",
            "railEnabled",
            "usbAdbEnabled",
            "ncmEnabled",
            "usbRuntimeTuningEnabled",
            "wifiRuntimeTuningEnabled",
            "proxyCoordinationEnabled",
            "socketBufferMode",
            "socketReceiveBufferBytes",
            "socketSendBufferBytes",
            "schedulingMode"
    )));

    private static final Set<String> ALLOWED_MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "AUTO", "MANUAL_OVERRIDE"
    )));

    private static final Set<String> ALLOWED_TIERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "T0", "T1", "T2", "T3"
    )));

    private static final Set<String> ALLOWED_SOCKET_BUFFER_MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "AUTO", "FIXED"
    )));

    private static final Set<String> ALLOWED_SCHEDULING_MODES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "AUTO", "BALANCED", "HIGH_THROUGHPUT", "LOW_LATENCY"
    )));

    private static final Set<String> ALLOWED_SEVERITIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "DEBUG", "INFO", "WARN", "ERROR"
    )));

    private IpcV2PolicyValidator() {
    }

    public static IpcV2Dtos.TransferPolicyPatch validateAndParsePatch(JsonObject patchObj)
            throws IpcV2ContractEngine.ContractException {
        if (patchObj == null) {
            throw invalidPolicyField("patch", "Policy patch object is required");
        }
        for (Map.Entry<String, JsonElement> entry : patchObj.entrySet()) {
            String key = entry.getKey();
            if (!ALLOWED_PATCH_KEYS.contains(key)) {
                throw invalidPolicyField(key, "Unknown or disallowed transfer policy patch field: " + key);
            }
            JsonElement val = entry.getValue();
            if ("socketReceiveBufferBytes".equals(key) || "socketSendBufferBytes".equals(key)) {
                if (val == null || val.isJsonNull()) {
                    continue;
                }
                if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isNumber()) {
                    throw invalidPolicyField(key, key + " must be an integer byte size");
                }
                long raw = val.getAsLong();
                if (raw < MIN_SOCKET_BUFFER_BYTES || raw > MAX_SOCKET_BUFFER_BYTES) {
                    throw invalidPolicyField(key, key + " out of range [" + MIN_SOCKET_BUFFER_BYTES
                            + ", " + MAX_SOCKET_BUFFER_BYTES + "]");
                }
                continue;
            }
            if (val == null || val.isJsonNull()) {
                throw invalidPolicyField(key, "Null value is not allowed for policy field: " + key);
            }
            if ("railEnabled".equals(key)) {
                if (!val.isJsonObject()) {
                    throw invalidPolicyField(key, "railEnabled must be a JSON object of rail->boolean");
                }
                JsonObject mapObj = val.getAsJsonObject();
                for (Map.Entry<String, JsonElement> railEntry : mapObj.entrySet()) {
                    if (railEntry.getKey() == null || railEntry.getKey().trim().isEmpty()) {
                        throw invalidPolicyField(key, "railEnabled keys must be non-empty");
                    }
                    JsonElement rv = railEntry.getValue();
                    if (rv == null || !rv.isJsonPrimitive() || !rv.getAsJsonPrimitive().isBoolean()) {
                        throw invalidPolicyField(key, "railEnabled[" + railEntry.getKey() + "] must be boolean");
                    }
                }
            } else if ("usbAdbEnabled".equals(key) || "ncmEnabled".equals(key)
                    || "usbRuntimeTuningEnabled".equals(key) || "wifiRuntimeTuningEnabled".equals(key)
                    || "proxyCoordinationEnabled".equals(key)) {
                if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isBoolean()) {
                    throw invalidPolicyField(key, key + " must be boolean");
                }
            } else {
                if (!val.isJsonPrimitive() || !val.getAsJsonPrimitive().isString()) {
                    throw invalidPolicyField(key, key + " must be a string");
                }
                String s = val.getAsString();
                if ("mode".equals(key) && !ALLOWED_MODES.contains(s)) {
                    throw invalidPolicyField(key, "Unsupported mode: " + s);
                } else if ("requestedTier".equals(key) && !ALLOWED_TIERS.contains(s)) {
                    throw invalidPolicyField(key, "Unsupported requestedTier: " + s);
                } else if ("socketBufferMode".equals(key) && !ALLOWED_SOCKET_BUFFER_MODES.contains(s)) {
                    throw invalidPolicyField(key, "Unsupported socketBufferMode: " + s);
                } else if ("schedulingMode".equals(key) && !ALLOWED_SCHEDULING_MODES.contains(s)) {
                    throw invalidPolicyField(key, "Unsupported schedulingMode: " + s);
                }
            }
        }
        return IpcJson.fromJson(patchObj, IpcV2Dtos.TransferPolicyPatch.class);
    }

    public static void validatePatchDto(IpcV2Dtos.TransferPolicyPatch patch)
            throws IpcV2ContractEngine.ContractException {
        if (patch == null) {
            throw invalidPolicyField("patch", "Policy patch is required");
        }
        if (patch.mode != null && !ALLOWED_MODES.contains(patch.mode)) {
            throw invalidPolicyField("mode", "Unsupported mode: " + patch.mode);
        }
        if (patch.requestedTier != null && !ALLOWED_TIERS.contains(patch.requestedTier)) {
            throw invalidPolicyField("requestedTier", "Unsupported requestedTier: " + patch.requestedTier);
        }
        if (patch.socketBufferMode != null && !ALLOWED_SOCKET_BUFFER_MODES.contains(patch.socketBufferMode)) {
            throw invalidPolicyField("socketBufferMode", "Unsupported socketBufferMode: " + patch.socketBufferMode);
        }
        if (patch.schedulingMode != null && !ALLOWED_SCHEDULING_MODES.contains(patch.schedulingMode)) {
            throw invalidPolicyField("schedulingMode", "Unsupported schedulingMode: " + patch.schedulingMode);
        }
        if (patch.socketReceiveBufferBytes != null
                && (patch.socketReceiveBufferBytes < MIN_SOCKET_BUFFER_BYTES
                || patch.socketReceiveBufferBytes > MAX_SOCKET_BUFFER_BYTES)) {
            throw invalidPolicyField("socketReceiveBufferBytes", "socketReceiveBufferBytes out of range");
        }
        if (patch.socketSendBufferBytes != null
                && (patch.socketSendBufferBytes < MIN_SOCKET_BUFFER_BYTES
                || patch.socketSendBufferBytes > MAX_SOCKET_BUFFER_BYTES)) {
            throw invalidPolicyField("socketSendBufferBytes", "socketSendBufferBytes out of range");
        }
    }

    public static IpcV2Dtos.ReconnectPolicy validateAndNormalizeReconnectPolicy(IpcV2Dtos.ReconnectPolicy input)
            throws IpcV2ContractEngine.ContractException {
        if (input == null) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "reconnectPolicy is required",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        IpcV2Dtos.ReconnectPolicy out = new IpcV2Dtos.ReconnectPolicy();
        out.enabled = input.enabled != null ? input.enabled : Boolean.FALSE;
        out.trustedPeersOnly = input.trustedPeersOnly != null ? input.trustedPeersOnly : Boolean.TRUE;
        long initMs = input.initialBackoffMs != null ? input.initialBackoffMs : 1000L;
        long maxMs = input.maxBackoffMs != null ? input.maxBackoffMs : 30000L;
        double mult = input.multiplier != null ? input.multiplier : 2.0d;
        double jitter = input.jitterRatio != null ? input.jitterRatio : 0.1d;
        int maxAttempts = input.maxAttempts != null ? input.maxAttempts : 5;

        if (initMs < 100L || initMs > 60000L) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "initialBackoffMs must be in [100, 60000]",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        if (maxMs < initMs || maxMs > 300000L) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "maxBackoffMs must be in [initialBackoffMs, 300000]",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        if (Double.isNaN(mult) || Double.isInfinite(mult) || mult < 1.0d || mult > 5.0d) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "multiplier must be finite in [1.0, 5.0]",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        if (Double.isNaN(jitter) || Double.isInfinite(jitter) || jitter < 0.0d || jitter > 0.5d) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "jitterRatio must be finite in [0.0, 0.5]",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        if (maxAttempts < 0 || maxAttempts > 100) {
            throw new IpcV2ContractEngine.ContractException(
                    JsonRpcError.INVALID_PARAMS,
                    "maxAttempts must be in [0, 100]",
                    IpcFrameLimits.reasonData("INVALID_RECONNECT_POLICY"));
        }
        out.initialBackoffMs = initMs;
        out.maxBackoffMs = maxMs;
        out.multiplier = mult;
        out.jitterRatio = jitter;
        out.maxAttempts = maxAttempts;
        return out;
    }

    public static void validateSeverityOrNull(String severity) throws IpcV2ContractEngine.ContractException {
        if (severity != null && !severity.trim().isEmpty()) {
            String upper = severity.trim().toUpperCase();
            if (!ALLOWED_SEVERITIES.contains(upper)) {
                throw new IpcV2ContractEngine.ContractException(
                        JsonRpcError.INVALID_PARAMS,
                        "Unsupported severity filter: " + severity,
                        IpcFrameLimits.reasonData("INVALID_SEVERITY"));
            }
        }
    }

    public static int tierRank(String tier) {
        if ("T0".equals(tier)) {
            return 0;
        }
        if ("T1".equals(tier)) {
            return 1;
        }
        if ("T2".equals(tier)) {
            return 2;
        }
        if ("T3".equals(tier)) {
            return 3;
        }
        return -1;
    }

    private static IpcV2ContractEngine.ContractException invalidPolicyField(String field, String message) {
        JsonObject data = IpcFrameLimits.reasonData(
                IpcFrameLimits.REASON_INVALID_POLICY_FIELD,
                "field",
                new JsonPrimitive(field));
        return new IpcV2ContractEngine.ContractException(JsonRpcError.INVALID_PARAMS, message, data);
    }
}
