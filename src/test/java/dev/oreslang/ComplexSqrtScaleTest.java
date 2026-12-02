package dev.oreslang;

import dev.oreslang.runtime.math.OresComplex;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ComplexSqrtScaleTest {
    private static void near(double expected, double actual) {
        assertTrue(Double.isFinite(actual));
        assertEquals(expected, actual, 4 * Math.ulp(expected));
    }

    @Test void finiteExtremeAndSmallComponents() {
        double hi = Double.MAX_VALUE;
        var large = new OresComplex(hi, hi).sqrt();
        near(0x1.19435caffa9f8p512, large.real());
        near(0x1.d203138f6c828p510, large.imaginary());
        var tiny = new OresComplex(0.0, Double.MIN_VALUE).sqrt();
        near(0x1.6a09e667f3bcdp-538, tiny.real());
        near(tiny.real(), tiny.imaginary());
        var positive = new OresComplex(1.0, 0x1p-100).sqrt();
        near(1.0, positive.real());
        near(0x1p-101, positive.imaginary());
        var negative = new OresComplex(-1.0, -0x1p-100).sqrt();
        near(0x1p-101, negative.real());
        near(-1.0, negative.imaginary());
        near(2.0, new OresComplex(4.0, 0.0).sqrt().real());
        near(-2.0, new OresComplex(-4.0, -0.0).sqrt().imaginary());
    }
}
