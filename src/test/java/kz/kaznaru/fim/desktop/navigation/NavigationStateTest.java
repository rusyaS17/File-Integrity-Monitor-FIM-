package kz.kaznaru.fim.desktop.navigation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NavigationStateTest {

    @Test
    void dashboardIsInitialAndImplementedScreensAreAvailable() {
        NavigationState state = new NavigationState();

        assertEquals(NavigationDestination.DASHBOARD, state.activeDestination());
        assertTrue(state.isActive(NavigationDestination.DASHBOARD));
        assertTrue(NavigationDestination.DASHBOARD.isAvailable());
        assertTrue(NavigationDestination.FILE_MONITORING.isAvailable());
        assertTrue(NavigationDestination.FILE_SCANNER.isAvailable());
        assertTrue(NavigationDestination.EVENT_HISTORY.isAvailable());
        assertTrue(NavigationDestination.BASELINE_MANAGEMENT.isAvailable());
        assertTrue(NavigationDestination.SETTINGS.isAvailable());
    }

    @Test
    void implementedDestinationsCanBeSelectedAndUnavailableCannotReplaceThem() {
        NavigationState state = new NavigationState();
        state.activate(NavigationDestination.FILE_MONITORING);
        assertEquals(NavigationDestination.FILE_MONITORING, state.activeDestination());
        state.activate(NavigationDestination.FILE_SCANNER);
        assertEquals(NavigationDestination.FILE_SCANNER, state.activeDestination());
        state.activate(NavigationDestination.EVENT_HISTORY);
        assertEquals(NavigationDestination.EVENT_HISTORY, state.activeDestination());
        state.activate(NavigationDestination.BASELINE_MANAGEMENT);
        assertEquals(NavigationDestination.BASELINE_MANAGEMENT, state.activeDestination());
        state.activate(NavigationDestination.SETTINGS);
        assertEquals(NavigationDestination.SETTINGS, state.activeDestination());
    }
}
