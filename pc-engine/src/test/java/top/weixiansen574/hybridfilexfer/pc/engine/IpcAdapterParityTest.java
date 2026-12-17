package top.weixiansen574.hybridfilexfer.pc.engine;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcMethods;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcError;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcRequest;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.JsonRpcDispatcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class IpcAdapterParityTest {
    @Test
    public void testNegotiationAndV2MethodSurface() throws Exception {
        try (PcEngineRuntime runtime = new PcEngineRuntime()) {
            JsonRpcDispatcher dispatcher = new JsonRpcDispatcher(runtime, null);
            JsonRpcRequest negotiate = request(IpcMethods.ENGINE_NEGOTIATE,
                    "{\"minIpcSchemaVersion\":1,\"maxIpcSchemaVersion\":2,\"requestedCapabilities\":[\"rail.hotplug.v1\"]}");
            JsonObject result = dispatcher.dispatchRequest(negotiate).response.result.getAsJsonObject();
            assertEquals(2, result.get("ipcSchemaVersion").getAsInt());
            assertFalse(result.getAsJsonArray("capabilities").toString().contains("rail.hotplug.v1"));

            JsonRpcRequest unsupported = request(IpcMethods.ENGINE_NEGOTIATE,
                    "{\"minIpcSchemaVersion\":3,\"maxIpcSchemaVersion\":4}");
            assertReason(dispatcher.dispatchRequest(unsupported).response.error, "IPC_SCHEMA_UNSUPPORTED");

            String[] methods = {IpcMethods.ENGINE_NEGOTIATE, IpcMethods.DIAG_GET_EVENTS,
                    IpcMethods.DIAG_EXPORT_SANITIZED, IpcMethods.AUTH_GET_PATH_REPORT,
                    IpcMethods.POLICY_GET, IpcMethods.POLICY_SET, IpcMethods.POLICY_APPLY_RECOMMENDATION,
                    IpcMethods.POLICY_EMERGENCY_ROLLBACK, IpcMethods.ROUTING_GET_DIAGNOSTICS,
                    IpcMethods.FS_QUICK_PATHS_LIST, IpcMethods.FS_BOOKMARKS_PUT,
                    IpcMethods.FS_BOOKMARKS_REMOVE, IpcMethods.SESSION_SET_RECONNECT_POLICY};
            for (String method : methods) {
                assertTrue("Negotiation must advertise " + method,
                        result.getAsJsonArray("supportedMethods").toString().contains(method));
            }
            JsonObject routing = dispatcher.dispatchRequest(request(IpcMethods.ROUTING_GET_DIAGNOSTICS, "{}"))
                    .response.result.getAsJsonObject();
            assertEquals("UNKNOWN", routing.getAsJsonObject("report").get("confidence").getAsString());
        }
    }

    private static JsonRpcRequest request(String method, String params) {
        JsonRpcRequest request = new JsonRpcRequest();
        request.method = method;
        request.params = JsonParser.parseString(params).getAsJsonObject();
        request.id = new com.google.gson.JsonPrimitive(1);
        return request;
    }

    private static void assertReason(JsonRpcError error, String expected) {
        assertNotNull(error);
        assertEquals(JsonRpcError.INVALID_PARAMS, error.code);
        assertNotNull(error.data);
        assertEquals(expected, error.data.getAsJsonObject().get("reasonCode").getAsString());
    }
}
