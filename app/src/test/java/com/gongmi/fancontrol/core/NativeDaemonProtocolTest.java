package com.gongmi.fancontrol.core;

import org.junit.Test;

import static org.junit.Assert.*;

public class NativeDaemonProtocolTest {
    @Test public void sameWireVersionIsNotTheSameDaemonBuild() {
        String digest = "a".repeat(64);
        String version = "OK proto=4 name=fanctld build=" + digest + " pid=42 born=123";
        assertTrue(NativeDaemon.matchesVersion(version, 42, digest));
        assertFalse(NativeDaemon.matchesVersion(version, 42, "b".repeat(64)));
        assertFalse(NativeDaemon.matchesVersion(version, 41, digest));
        assertFalse(NativeDaemon.matchesVersion(version.replace("proto=4", "proto=3"), 42, digest));
        assertFalse(NativeDaemon.matchesVersion(version.replace("born=123", "born=invalid"), 42, digest));
        assertFalse(NativeDaemon.matchesVersion(null, 42, digest));
    }

    @Test public void anInvalidDutyIsNotZeroOrACachedDuty() {
        assertEquals(-1, NativeDaemon.parseStatus("OK pwm=65 pv=0 owner=system").pwm);
        assertEquals(0, NativeDaemon.parseStatus("OK pwm=0 pv=1 owner=daemon").pwm);
        assertEquals(65, NativeDaemon.parseStatus("OK pwm=65 pv=1 owner=daemon").pwm);
        assertEquals(-1, NativeDaemon.parseStatus("OK pwm=65 owner=unverified").pwm);
        assertEquals("release_pending", NativeDaemon.parseStatus("OK owner=release_pending").owner);
        assertNull(NativeDaemon.parseStatus("ERR stopped"));
    }
}
