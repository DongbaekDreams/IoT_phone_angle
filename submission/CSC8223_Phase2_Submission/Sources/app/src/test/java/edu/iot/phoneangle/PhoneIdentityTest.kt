package edu.iot.phoneangle

import edu.iot.phoneangle.data.ClientRole
import edu.iot.phoneangle.data.PhonePose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneIdentityTest {

    private val peruSet = setOf(PhonePose.SCREEN_UP, PhonePose.SCREEN_DOWN, PhonePose.PORTRAIT_UP)
    private val canadaSet = setOf(PhonePose.PORTRAIT_DOWN, PhonePose.LANDSCAPE_LEFT, PhonePose.LANDSCAPE_RIGHT)

    @Test
    fun peru_alwaysFlatAndUpright() {
        for (role in ClientRole.entries) {
            assertEquals(peruSet, PhoneIdentity.trainingPoses(Nationality.PERU, role))
        }
    }

    @Test
    fun canada_alwaysTheOtherThree() {
        for (role in ClientRole.entries) {
            assertEquals(canadaSet, PhoneIdentity.trainingPoses(Nationality.CANADA, role))
        }
    }

    @Test
    fun canadaAndPeru_areComplementary() {
        val canada = PhoneIdentity.trainingPoses(Nationality.CANADA, ClientRole.CLIENT_A)
        val peru = PhoneIdentity.trainingPoses(Nationality.PERU, ClientRole.CLIENT_A)
        assertTrue(canada.intersect(peru).isEmpty())
        assertEquals(PhonePose.entries.toSet(), canada.union(peru))
    }
}
