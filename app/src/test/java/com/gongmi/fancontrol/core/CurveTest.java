package com.gongmi.fancontrol.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CurveTest {
    @Test public void interpolatesBetweenPoints() {
        Curve c = new Curve(java.util.Arrays.asList(
                new Curve.Point(40, 20), new Curve.Point(60, 80)));
        assertEquals(20, c.pwmAt(40));
        assertEquals(50, c.pwmAt(50));
        assertEquals(80, c.pwmAt(60));
    }

    @Test public void clampsOutsideRange() {
        Curve c = Curve.defaults();
        assertEquals(0, c.pwmAt(10));
        assertEquals(100, c.pwmAt(120));
    }

    @Test public void parseRoundTrips() {
        Curve a = Curve.performance();
        Curve b = Curve.parse(a.serialize());
        assertNotNull(b);
        assertEquals(a.size(), b.size());
        assertEquals(a.serialize(), b.serialize());
    }

    @Test public void rejectsDecreasingPwm() {
        Curve c = new Curve(java.util.Arrays.asList(
                new Curve.Point(40, 80), new Curve.Point(50, 40)));
        assertNotNull(c.validate());
        assertNull(Curve.parse(c.serialize()));
    }

    @Test public void rejectsDuplicateTemperatures() {
        Curve c = new Curve(java.util.Arrays.asList(
                new Curve.Point(40, 20), new Curve.Point(40, 30)));
        assertNotNull(c.validate());
    }

    @Test public void parseSortsInput() {
        Curve c = Curve.parse("60,80;40,20;50,50");
        assertNotNull(c);
        assertEquals(40f, c.get(0).temp, 0.01f);
        assertEquals(60f, c.get(2).temp, 0.01f);
    }

    @Test public void pwmNeverExceeds100() {
        Curve c = new Curve(java.util.Arrays.asList(
                new Curve.Point(30, 0), new Curve.Point(90, 100)));
        for (int t = 20; t <= 110; t++) {
            int pwm = c.pwmAt(t);
            assertTrue(pwm >= 0 && pwm <= 100);
        }
    }
}
