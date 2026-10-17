package com.gongmi.fancontrol.core;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PwmPlannerTest {
    @Test public void systemModeNeverWritesPwm() {
        assertEquals(-1, PwmPlanner.target(Config.MODE_SYSTEM, 50, Curve.defaults(), 45, true));
    }

    @Test public void manualModeUsesManualValue() {
        assertEquals(51, PwmPlanner.target(Config.MODE_MANUAL, 51, Curve.defaults(), 45, true));
    }

    @Test public void autoModeNeedsValidTemperature() {
        assertEquals(-1, PwmPlanner.target(Config.MODE_AUTO, 51, Curve.defaults(), 0, false));
        assertEquals(Curve.defaults().pwmAt(50),
                PwmPlanner.target(Config.MODE_AUTO, 51, Curve.defaults(), 50, true));
    }

    @Test public void slewLimitsStep() {
        assertEquals(20, PwmPlanner.slew(10, 100, 10));
        assertEquals(30, PwmPlanner.slew(40, 10, 10));
        assertEquals(100, PwmPlanner.slew(95, 100, 10));
        assertEquals(50, PwmPlanner.slew(-1, 50, 8));
    }
}
