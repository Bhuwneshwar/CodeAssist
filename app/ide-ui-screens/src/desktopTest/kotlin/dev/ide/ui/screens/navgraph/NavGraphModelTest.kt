package dev.ide.ui.screens.navgraph

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NavGraphModelTest {

    @Test
    fun parsesAndRoundTripsNavigationXmlWithActionsArgumentsAndDeepLinks() {
        val sample = """
            <?xml version="1.0" encoding="utf-8"?>
            <navigation xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:app="http://schemas.android.com/apk/res-auto"
                xmlns:tools="http://schemas.android.com/tools"
                android:id="@+id/main_nav"
                app:startDestination="@id/homeFragment">

                <fragment
                    android:id="@+id/homeFragment"
                    android:name="com.acme.ui.HomeFragment"
                    android:label="Home"
                    tools:layout="@layout/fragment_home">
                    <action
                        android:id="@+id/action_home_to_detail"
                        app:destination="@id/detailFragment" />
                </fragment>

                <fragment
                    android:id="@+id/detailFragment"
                    android:name="com.acme.ui.DetailFragment"
                    tools:layout="@layout/fragment_detail">
                    <argument
                        android:name="itemId"
                        app:argType="string"
                        android:defaultValue="none" />
                    <deepLink app:uri="acme://detail/{itemId}" />
                </fragment>
            </navigation>
        """.trimIndent()

        assertTrue(NavGraphCodec.isNavigationXmlFile("/proj/app/src/main/res/navigation/main_nav.xml"))

        val doc = NavGraphCodec.parse(sample)
        assertTrue(doc.parseErrors.isEmpty())
        assertEquals("main_nav", doc.graphId)
        assertEquals("homeFragment", doc.startDestination)
        assertEquals(2, doc.destinations.size)
        assertEquals("detailFragment", doc.destinations[0].actions.single().destinationId)
        assertEquals("itemId", doc.destinations[1].arguments.single().name)
        assertEquals("acme://detail/{itemId}", doc.destinations[1].deepLinks.single().uri)

        val mutated = NavGraphCodec.addDestination(doc, NavDestinationKind.DIALOG, "confirmDialog", "com.acme.ui.ConfirmDialog")
            .let { NavGraphCodec.addAction(it, "detailFragment", "confirmDialog") }
        val serialized = NavGraphCodec.serialize(mutated)
        val reparsed = NavGraphCodec.parse(serialized)
        assertEquals(3, reparsed.destinations.size)
        assertEquals("confirmDialog", reparsed.destinations[1].actions.single().destinationId)
    }
}
