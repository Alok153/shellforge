package com.termfold.app.ui.components

import com.termfold.app.ui.screens.SettingsPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootSwipeRouterTest {
    private val width = 1000f
    private val min = 56f

    @Test
    fun `left-to-right swipe in left third opens drawer`() {
        // Exactly at the 33% boundary still belongs to the drawer edge zone.
        assertEquals(
            RootSwipeAction.OPEN_DRAWER,
            RootSwipeRouter.route(startX = 330f, width = width, dx = 120f, dy = 4f, minDistance = min),
        )
        assertEquals(
            RootSwipeAction.OPEN_DRAWER,
            RootSwipeRouter.route(startX = 10f, width = width, dx = 56f, dy = 0f, minDistance = min),
        )
    }

    @Test
    fun `left-to-right swipe past third goes to previous tab`() {
        assertEquals(
            RootSwipeAction.PREVIOUS_TAB,
            RootSwipeRouter.route(startX = 331f, width = width, dx = 120f, dy = 4f, minDistance = min),
        )
    }

    @Test
    fun `right-to-left swipe always goes to next tab`() {
        assertEquals(
            RootSwipeAction.NEXT_TAB,
            RootSwipeRouter.route(startX = 10f, width = width, dx = -120f, dy = 4f, minDistance = min),
        )
        assertEquals(
            RootSwipeAction.NEXT_TAB,
            RootSwipeRouter.route(startX = 900f, width = width, dx = -120f, dy = 4f, minDistance = min),
        )
    }

    @Test
    fun `short or vertical drags stay with the list`() {
        assertEquals(
            RootSwipeAction.NONE,
            RootSwipeRouter.route(startX = 100f, width = width, dx = 55f, dy = 0f, minDistance = min),
        )
        // Equal to 1.35x vertical bias is still vertical.
        assertEquals(
            RootSwipeAction.NONE,
            RootSwipeRouter.route(startX = 100f, width = width, dx = 135f, dy = 100f, minDistance = min),
        )
        assertEquals(
            RootSwipeAction.NONE,
            RootSwipeRouter.route(startX = 100f, width = width, dx = 200f, dy = 300f, minDistance = min),
        )
        assertEquals(
            RootSwipeAction.NONE,
            RootSwipeRouter.route(startX = 100f, width = 0f, dx = 200f, dy = 0f, minDistance = min),
        )
        assertEquals(
            RootSwipeAction.NONE,
            RootSwipeRouter.route(startX = 100f, width = width, dx = 200f, dy = 0f, minDistance = 0f),
        )
    }

    @Test
    fun `root swipes are disabled on Local Models and other settings sub-screens`() {
        assertFalse(rootTabSwipesEnabled(NavTab.SETTINGS, SettingsPage.LocalModels))
        assertFalse(rootTabSwipesEnabled(NavTab.SETTINGS, SettingsPage.Adb))
        assertFalse(rootTabSwipesEnabled(NavTab.SETTINGS, SettingsPage.Sandbox))
        assertTrue(rootTabSwipesEnabled(NavTab.SETTINGS, SettingsPage.Main))
        assertTrue(rootTabSwipesEnabled(NavTab.FOLDERS, SettingsPage.LocalModels))
        assertTrue(rootTabSwipesEnabled(NavTab.FILES, SettingsPage.Main))
        assertTrue(rootTabSwipesEnabled(NavTab.APPS, SettingsPage.Main))
    }

    @Test
    fun `tab order matches settings apps files projects`() {
        assertEquals(NavTab.FILES, RootSwipeRouter.next(NavTab.FOLDERS))
        assertEquals(NavTab.APPS, RootSwipeRouter.next(NavTab.FILES))
        assertEquals(NavTab.SETTINGS, RootSwipeRouter.next(NavTab.APPS))
        assertNull(RootSwipeRouter.next(NavTab.SETTINGS))

        assertEquals(NavTab.APPS, RootSwipeRouter.previous(NavTab.SETTINGS))
        assertEquals(NavTab.FILES, RootSwipeRouter.previous(NavTab.APPS))
        assertEquals(NavTab.FOLDERS, RootSwipeRouter.previous(NavTab.FILES))
        assertNull(RootSwipeRouter.previous(NavTab.FOLDERS))
    }
}
