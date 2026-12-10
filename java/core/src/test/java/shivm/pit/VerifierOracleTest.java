package shivm.pit;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.ShapesModel;
import shivm.verifier.Verifier;

/**
 * Oracle 1 (the certificate): the (possibly mutated) compiler compiles every fixture shapes graph and the
 * independent verifier checks the exact certificate bytes. The test fails (kills the mutant) only when the
 * verifier rejects a certificate. Compiler crashes are ignored here; CrashOracleTest records them.
 */
class VerifierOracleTest {
    @Test
    void verifierAcceptsEveryCertificate() throws Exception {
        Assumptions.assumeTrue(Fixtures.root() != null, "no fixtures");
        for (Fixtures.Case c : Fixtures.verifierCases()) {
            byte[] cert;
            try {
                ShapesModel m = ShapesModel.parse(c.graph(), new Dict());
                cert = Certificate.utf8(Certificate.compile(m, c.raw(), c.base()));
            } catch (Exception | StackOverflowError e) {
                continue;
            }
            Verifier.Outcome o = Verifier.verify(c.raw(), c.lang(), cert);
            if (!o.accepted()) fail("verifier rejected fixture " + c.id() + ": " + o.codes());
        }
    }
}
