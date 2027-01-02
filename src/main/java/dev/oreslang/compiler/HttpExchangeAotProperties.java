package dev.oreslang.compiler;

/** Closed scalar property ABI shared by the offline root and receive emitters. */
final class HttpExchangeAotProperties {
    enum Scalar { TEXT, INT, BOOL }
    record Property(Scalar scalar, String method) {
        String read(String receiver) {
            return (scalar == Scalar.INT ? "(long)" : "") + "(" + receiver + ")." + method + "()";
        }
    }

    private HttpExchangeAotProperties() { }

    static Property resolve(String member) {
        return switch (member) {
            case "method", "target" -> new Property(Scalar.TEXT, member);
            case "operation_id" -> new Property(Scalar.TEXT, "operationId");
            case "request_id" -> new Property(Scalar.TEXT, "requestId");
            case "server_timing" -> new Property(Scalar.TEXT, "serverTiming");
            case "path_size" -> new Property(Scalar.INT, "pathSize");
            case "can_respond" -> new Property(Scalar.BOOL, "canRespond");
            case "actor_startup_ns" -> new Property(Scalar.INT, "startupNanos");
            case "move_to_claim_ns" -> new Property(Scalar.INT, "transferNanos");
            case "admitted_ns" -> new Property(Scalar.INT, "admittedNanos");
            case "http_queued_ns" -> new Property(Scalar.INT, "queuedNanos");
            case "accept_ready_ns" -> new Property(Scalar.INT, "acceptReadyNanos");
            case "pipeline_id" -> new Property(Scalar.INT, "pipelineId");
            case "contract_id" -> new Property(Scalar.INT, "contractId");
            default -> null;
        };
    }
}
