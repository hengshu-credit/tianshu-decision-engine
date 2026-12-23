package com.hengshucredit.rule.server.service.python;

import com.google.protobuf.ByteString;
import com.hengshucredit.rule.server.python.protocol.BuildRequest;
import com.hengshucredit.rule.server.python.protocol.Document;
import com.hengshucredit.rule.server.python.protocol.PythonRuntimeGrpc;
import com.hengshucredit.rule.server.python.protocol.Scope;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

public class PythonDeviceProfilesTest {
    private final List<Server> servers = new ArrayList<>();
    private final List<BuildRequest> requests = new CopyOnWriteArrayList<>();

    private String start(boolean gpu) throws IOException {
        Server server = ServerBuilder.forPort(0).addService(new PythonRuntimeGrpc.PythonRuntimeImplBase() {
            @Override public void getProfiles(Scope request, StreamObserver<Document> response) {
                reply(response, "[{\"id\":\"cpu\",\"available\":true},{\"id\":\"gpu\",\"available\":" + gpu + "}]");
            }

            @Override public void buildEnvironment(BuildRequest request, StreamObserver<Document> response) {
                requests.add(request);
                reply(response, "{\"state\":\"PENDING\"}");
            }
        }).build().start();
        servers.add(server);
        return "127.0.0.1:" + server.getPort();
    }

    private static void reply(StreamObserver<Document> response, String json) {
        response.onNext(Document.newBuilder().setJson(ByteString.copyFromUtf8(json)).build());
        response.onCompleted();
    }

    @Test public void gpuRequiresAllReplicasAndDirectBuildCannotBypassDetection() throws Exception {
        for (boolean available : List.of(false, true)) {
            requests.clear();
            var client = new PythonRuntimeClient(start(true) + "," + start(available), "a".repeat(32),
                    "b".repeat(32), "local-test-key", Path.of("."), "", false, 4, 3);
            try {
                var profiles = client.profiles();
                assertTrue(profiles.getJSONObject(0).getBooleanValue("available"));
                assertEquals(available, profiles.getJSONObject(1).getBooleanValue("available"));
                if (!available) {
                    assertTrue(assertThrows(IllegalArgumentException.class,
                            () -> client.build(null, "全量", List.of("hscredit[all]"), "gpu")).getMessage().contains("节点 2"));
                    assertTrue(requests.isEmpty());
                    client.build(null, "轻量", List.of(), "cpu");
                } else {
                    client.build(null, "全量", List.of("hscredit[all]"), "gpu");
                }
                assertEquals(1, requests.size());
                assertEquals(available ? "gpu" : "cpu", requests.get(0).getProfile());
                assertEquals(available ? List.of("hscredit[all]") : List.of(), requests.get(0).getRequirementsList());
            } finally {
                client.close();
                servers.forEach(Server::shutdownNow);
                servers.clear();
            }
        }
    }
}
