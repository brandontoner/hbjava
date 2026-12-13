package com.brandontoner.hbjava;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class MainTest {
    @Test
    void mainClassIsReachable() {
        assertNotNull(Main.class.getName());
    }
}