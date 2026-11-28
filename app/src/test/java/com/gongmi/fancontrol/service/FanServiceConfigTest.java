package com.gongmi.fancontrol.service;

import com.gongmi.fancontrol.core.Config;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class FanServiceConfigTest {
    @Test public void restartCanApplyPersistedManualPwmWithTheMode() {
        assertEquals("MODE manual 42", FanService.modeCommand(Config.MODE_MANUAL, 42));
        assertEquals("MODE manual 0", FanService.modeCommand(Config.MODE_MANUAL, -1));
        assertEquals("MODE manual 100", FanService.modeCommand(Config.MODE_MANUAL, 101));
        assertEquals("MODE system", FanService.modeCommand(Config.MODE_SYSTEM, 42));
        assertEquals("MODE auto", FanService.modeCommand(Config.MODE_AUTO, 42));
    }
}
