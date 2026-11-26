package nodomain.freeyourgadget.gadgetbridge.service.devices.huami.zeppos.workouts

import nodomain.freeyourgadget.gadgetbridge.test.TestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeppOsExerciseCatalogTest : TestBase() {
    @Test
    fun testParses() {
        val catalog = ZeppOsExerciseCatalog.INSTANCE
        assertEquals(1133, catalog.exercises().size)
        assertEquals(1133, catalog.exercises(ZeppOsExerciseLists.STRENGTH).size)
        assertTrue(catalog.exercises().all { it is ZeppOsExercise })

        val benchPress = catalog.exerciseFor("bench_press")!!
        assertEquals(6, benchPress.actionType)
        assertEquals("Bench Press", benchPress.actionName)
        assertEquals(listOf(5, 6), benchPress.mainPositions)
        assertEquals(setOf("chest", "front_delts", "triceps"), benchPress.filters["muscle"])
    }

    @Test
    fun testFilters() {
        val catalog = ZeppOsExerciseCatalog.INSTANCE
        assertEquals(listOf("muscle"), catalog.filters().map { it.id })
        assertEquals(22, catalog.filters().single().values.size)
        val used = catalog.exercises().flatMapTo(mutableSetOf()) { it.filters["muscle"].orEmpty() }
        assertEquals(catalog.filters().single().values.map { it.id }.toSet(), used)
    }

    /**
     * An exercise with no position at all goes in "Others".
     */
    @Test
    fun testEveryExerciseHasAMuscle() {
        val exercises = ZeppOsExerciseCatalog.INSTANCE.exercises()
        assertTrue(exercises.all { it.filters["muscle"].orEmpty().isNotEmpty() })
        assertEquals(12, exercises.count { it.filters["muscle"] == setOf("others") })
    }

    /**
     * All actionTypes should be unique.
     */
    @Test
    fun testActionTypesAreUnique() {
        val exercises = ZeppOsExerciseCatalog.INSTANCE.exercises().map { it as ZeppOsExercise }
        assertEquals(exercises.size, exercises.map { it.actionType }.toSet().size)
    }

    /**
     * Action types observed on an Amazfit Active 2 (firmware 7.26.0.3), by selecting the exercise
     * in the vendor app and reading the raw STRENGTH_SET payload the watch sent.
     */
    @Test
    fun testObservedActionTypes() {
        val catalog = ZeppOsExerciseCatalog.INSTANCE
        val expected = mapOf(
            7 to "Sit Up Holds",
            9 to "Dumbbell Flys",
            62 to "Push-up",
            99 to "Barbell Snatch",
            114 to "Butterfly Machine Reverse Flys",
            1046 to "Basic Russian Twist",
            1062 to "Ab Wheel Baby Pose",
            1410 to "Alligator Crawl",
        )
        expected.forEach { (actionType, name) ->
            assertEquals("actionType $actionType", name, catalog.exerciseForActionType(actionType)?.name)
        }
    }
}
