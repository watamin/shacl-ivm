package shivm.harness;

import java.io.ByteArrayOutputStream;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFDataMgr;
import shivm.cert.Certificate;
import shivm.shapes.ShapesModel;
import shivm.verifier.Verifier;

/**
 * Deployment path used by the harnesses: compile the certificate, verify the exact bytes with the
 * independent verifier, and hand the maintainer a binding to the verified digest.
 */
public final class Certify {
    private Certify() {}

    public static final class Rejected extends RuntimeException {
        public final Verifier.Outcome outcome;
        Rejected(Verifier.Outcome o) { super("certificate rejected: " + o.reasons()); outcome = o; }
    }

    public static Certificate.Binding deploy(ShapesModel m, byte[] raw, Lang lang, String base) {
        byte[] cert = Certificate.utf8(Certificate.compile(m, raw, base));
        Verifier.Outcome o = Verifier.verify(raw, lang, cert);
        if (!o.accepted()) throw new Rejected(o);
        return new Certificate.Binding(raw, base, o.certificateSha256());
    }

    /** N-Triples bytes of an in-memory shapes graph (all IRIs absolute, so the base is irrelevant). */
    public static byte[] ntriples(org.apache.jena.graph.Graph g) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        RDFDataMgr.write(bo, g, Lang.NTRIPLES);
        return bo.toByteArray();
    }
}
