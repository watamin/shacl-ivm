package shivm.pit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import shivm.cert.Certificate;
import shivm.rdf.Dict;
import shivm.shapes.ShapesModel;

/** Oracle 2 (crash): the mutated compiler throws on some fixture (a loud failure, no plan is produced). */
class CrashOracleTest {
    @Test
    void compilerDoesNotCrash() throws Exception {
        Assumptions.assumeTrue(Fixtures.root() != null, "no fixtures");
        for (Fixtures.Case c : Fixtures.verifierCases()) {
            ShapesModel m = ShapesModel.parse(c.graph(), new Dict());
            Certificate.compile(m, c.raw(), c.base());
        }
    }
}
