package ledgerline.recon;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The JSON shape shared by POST and GET (DESIGN 13.1.4): fixed field order, absent values as null. */
final class ReconBodies {

    private final JsonMapper json;

    ReconBodies(JsonMapper json) {
        this.json = json;
    }

    String run(ReconRun run) {
        ObjectNode body = json.createObjectNode();
        body.put("runId", run.runId().toString());
        body.put("valueDate", run.valueDate().toString());
        body.put("fileSha256", run.fileSha256());
        body.put("rowCount", run.rowCount());
        body.put("matched", run.matched());
        body.put("breakCount", run.breakCount());
        body.put("driftAmount", run.driftAmount());
        ArrayNode breaks = body.putArray("breaks");
        run.breaks().forEach(b -> breaks.add(reconBreak(b)));
        return json.writeValueAsString(body);
    }

    private ObjectNode reconBreak(ReconBreak b) {
        ObjectNode node = json.createObjectNode();
        node.put("type", b.type().name());
        node.put("transferRef", b.transferRef().toString());
        node.put("bankRef", b.bankRef());
        if (b.ledgerAmount() == null) {
            node.putNull("ledgerAmount");
        } else {
            node.put("ledgerAmount", b.ledgerAmount().longValue());
        }
        if (b.bankAmount() == null) {
            node.putNull("bankAmount");
        } else {
            node.put("bankAmount", b.bankAmount().longValue());
        }
        node.put("ledgerDate", b.ledgerDate() == null ? null : b.ledgerDate().toString());
        node.put("bankDate", b.bankDate() == null ? null : b.bankDate().toString());
        return node;
    }
}
