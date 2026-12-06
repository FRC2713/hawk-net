package org.frc2713.scouting.data

import org.frc2713.hawknet.RecordTypes
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

object SampleRecordFactory {
    private val stations = listOf("red_1", "red_2", "red_3", "blue_1", "blue_2", "blue_3")
    private val teams = listOf(2713, 125, 195, 254, 1678, 1768, 2370, 5813, 6328, 9999)

    fun createSampleJson(
        originPeerId: String,
        scouterLabel: String,
        matchNumber: Int = Random.nextInt(1, 80),
        uuid: String = UUID.randomUUID().toString(),
        padBytes: Int = 0,
    ): Pair<String, String> {
        val teamNumber = teams.random()
        val station = stations.random()

        val report = JSONObject().apply {
            put("uuid", uuid)
            put("schema_version", 1)
            put("year", 2026)
            put("event_key", "2026mawor")
            put("match_key", "2026mawor_qm$matchNumber")
            put("match_attempt", 1)
            put("team_number", teamNumber)
            put("alliance_station", station)
            put("scouter_id", scouterLabel)
            put("pre_match", JSONObject().apply {
                put("starting_position", "center")
                put("preloaded", true)
            })
            put("actions", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "score")
                    put("phase", "auto")
                    put("value", Random.nextInt(1, 5))
                    put("t_s", 12.4)
                })
                put(JSONObject().apply {
                    put("type", "score")
                    put("phase", "teleop")
                    put("value", Random.nextInt(3, 15))
                    put("t_s", 74.2)
                })
            })
            put("post_match", JSONObject().apply {
                put("climb", listOf("none", "shallow", "deep").random())
                put("notes", "POC sync test from $scouterLabel ($originPeerId)")
            })
        }

        if (padBytes > 0) {
            val actions = report.getJSONArray("actions")
            val rng = Random(matchNumber * 997 + 13)
            while (report.toString().length < padBytes) {
                actions.put(
                    JSONObject().apply {
                        put("type", listOf("score", "pickup", "miss", "defense", "pass")[rng.nextInt(5)])
                        put("phase", if (rng.nextInt(5) == 0) "auto" else "teleop")
                        put("value", rng.nextInt(1, 6))
                        put("t_s", rng.nextInt(0, 1500) / 10.0)
                        put("x", rng.nextInt(0, 1650) / 100.0)
                        put("y", rng.nextInt(0, 820) / 100.0)
                    },
                )
            }
        }

        return uuid to report.toString()
    }

    fun summarize(recordType: String, jsonPayload: String): String {
        return try {
            val obj = JSONObject(jsonPayload)
            when (recordType) {
                RecordTypes.MATCH_REPORT -> {
                    val team = obj.optInt("team_number", 0)
                    val match = obj.optString("match_key", "")
                    val scouter = obj.optString("scouter_id", "")
                    if (team > 0 && match.isNotEmpty()) {
                        "Team $team | $match | $scouter"
                    } else {
                        jsonPayload.take(64)
                    }
                }
                else -> {
                    val summary = obj.optString("summary", "")
                    summary.ifEmpty { jsonPayload.take(64) }
                }
            }
        } catch (_: Exception) {
            jsonPayload.take(64)
        }
    }
}
