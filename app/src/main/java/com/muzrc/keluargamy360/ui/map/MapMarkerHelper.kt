package com.muzrc.keluargamy360.ui.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.muzrc.keluargamy360.data.model.DecryptedMemberLocation
import com.muzrc.keluargamy360.data.model.HistoryPoint
import com.muzrc.keluargamy360.data.model.SafePlace
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

object MapMarkerHelper {

    const val OFFLINE_THRESHOLD_MS = 15L * 60L * 1000L

    private const val PLACES_POLYGON_SOURCE_ID = "keluargamy360-places-polygon-source"
    private const val PLACES_FILL_LAYER_ID = "keluargamy360-places-fill"
    private const val PLACES_STROKE_LAYER_ID = "keluargamy360-places-stroke"
    private const val PLACES_POINT_SOURCE_ID = "keluargamy360-places-point-source"
    private const val PLACES_CENTER_DOT_LAYER_ID = "keluargamy360-places-center-dot"
    private const val PLACES_LABEL_LAYER_ID = "keluargamy360-places-label"

    private const val HISTORY_SOURCE_ID = "keluargamy360-history-source"
    private const val HISTORY_LINE_LAYER_ID = "keluargamy360-history-line"

    private const val MEMBERS_SOURCE_ID = "keluargamy360-members-source"
    const val MEMBERS_SYMBOL_LAYER_ID = "keluargamy360-members-symbol"

    private const val EARTH_RADIUS_METERS = 6_378_137.0
    private const val STATUS_ACTIVE = 0
    private const val STATUS_MOVING = 1
    private const val STATUS_OFFLINE = 2
    private const val STATUS_WAITING = 3

    private val badgeSignatureCache = mutableMapOf<String, String>()
    private val placeLabelSignatureCache = mutableMapOf<String, String>()

    fun clearCache() {
        badgeSignatureCache.clear()
        placeLabelSignatureCache.clear()
    }

    private fun isValidCoordinate(lat: Double, lng: Double): Boolean {
        return lat.isFinite() &&
            lng.isFinite() &&
            lat in -90.0..90.0 &&
            lng in -180.0..180.0 &&
            !(lat == 0.0 && lng == 0.0)
    }

    fun setupLayers(style: Style) {
        if (!style.isFullyLoaded) return
        clearCache()

        runCatching {
            // 1. Lapisan poligon geografi zon selamat (jejari meter sebenar)
            if (style.getSource(PLACES_POLYGON_SOURCE_ID) == null) {
                style.addSource(GeoJsonSource(PLACES_POLYGON_SOURCE_ID))
            }
            if (style.getLayer(PLACES_FILL_LAYER_ID) == null) {
                val placeFill = FillLayer(PLACES_FILL_LAYER_ID, PLACES_POLYGON_SOURCE_ID).withProperties(
                    PropertyFactory.fillColor("#2E7D32"),
                    PropertyFactory.fillOpacity(0.20f)
                )
                style.addLayer(placeFill)
            }
            if (style.getLayer(PLACES_STROKE_LAYER_ID) == null) {
                val placeStroke = LineLayer(PLACES_STROKE_LAYER_ID, PLACES_POLYGON_SOURCE_ID).withProperties(
                    PropertyFactory.lineColor("#2E7D32"),
                    PropertyFactory.lineWidth(2f),
                    PropertyFactory.lineOpacity(0.85f)
                )
                style.addLayer(placeStroke)
            }

            // 2. Titik pusat zon (kekal kelihatan apabila peta dizum jauh)
            if (style.getSource(PLACES_POINT_SOURCE_ID) == null) {
                style.addSource(GeoJsonSource(PLACES_POINT_SOURCE_ID))
            }
            if (style.getLayer(PLACES_CENTER_DOT_LAYER_ID) == null) {
                val centerDot = CircleLayer(PLACES_CENTER_DOT_LAYER_ID, PLACES_POINT_SOURCE_ID).withProperties(
                    PropertyFactory.circleRadius(4.5f),
                    PropertyFactory.circleColor("#2E7D32"),
                    PropertyFactory.circleStrokeWidth(1.5f),
                    PropertyFactory.circleStrokeColor("#FFFFFF")
                )
                style.addLayer(centerDot)
            }

            // 3. Garisan sejarah laluan 7 hari
            if (style.getSource(HISTORY_SOURCE_ID) == null) {
                style.addSource(GeoJsonSource(HISTORY_SOURCE_ID))
            }
            if (style.getLayer(HISTORY_LINE_LAYER_ID) == null) {
                val historyLine = LineLayer(HISTORY_LINE_LAYER_ID, HISTORY_SOURCE_ID).withProperties(
                    PropertyFactory.lineColor("#7B1FA2"),
                    PropertyFactory.lineWidth(5f),
                    PropertyFactory.lineOpacity(0.85f),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                )
                style.addLayer(historyLine)
            }

            // 4. Lencana nama zon selamat berasaskan bitmap (serasi mod Cerah, Gelap & Satelit tanpa glyphs)
            if (style.getLayer(PLACES_LABEL_LAYER_ID) == null) {
                val placeLabel = SymbolLayer(PLACES_LABEL_LAYER_ID, PLACES_POINT_SOURCE_ID).withProperties(
                    PropertyFactory.iconImage(Expression.get("labelIconId")),
                    PropertyFactory.iconAllowOverlap(false),
                    PropertyFactory.iconIgnorePlacement(false),
                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_TOP),
                    PropertyFactory.iconOffset(arrayOf(0f, 0.55f))
                )
                placeLabel.setMinZoom(12f)
                style.addLayer(placeLabel)
            }

            // 5. Pin ahli keluarga (sentiasa di lapisan paling atas)
            if (style.getSource(MEMBERS_SOURCE_ID) == null) {
                style.addSource(GeoJsonSource(MEMBERS_SOURCE_ID))
            }
            if (style.getLayer(MEMBERS_SYMBOL_LAYER_ID) == null) {
                val symbolLayer = SymbolLayer(MEMBERS_SYMBOL_LAYER_ID, MEMBERS_SOURCE_ID).withProperties(
                    PropertyFactory.iconImage(Expression.get("iconId")),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM)
                )
                style.addLayer(symbolLayer)
            }
        }
    }

    /**
     * Mengesan sama ada pengguna mengetik penanda ahli keluarga pada peta.
     * Enjin MapLibre sudah memadankan keseluruhan kotak piksel bitmap SymbolLayer,
     * jadi kotak simetri ±18dp berskala ketumpatan skrin mengelakkan klik hantu di ruang kosong.
     */
    fun findClickedMemberUid(
        map: MapLibreMap,
        tapLatLng: LatLng,
        density: Float = 2.5f
    ): String? {
        return try {
            val style = map.style
            if (style == null || !style.isFullyLoaded) return null
            val screenPt = map.projection.toScreenLocation(tapLatLng)
            val halfBox = 18f * density.coerceIn(1f, 4f)
            val hitBox = RectF(
                screenPt.x - halfBox,
                screenPt.y - halfBox,
                screenPt.x + halfBox,
                screenPt.y + halfBox
            )
            val features = map.queryRenderedFeatures(hitBox, MEMBERS_SYMBOL_LAYER_ID)
            features.firstOrNull()?.getStringProperty("uid")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun updateHistoryRoute(map: MapLibreMap, points: List<HistoryPoint>) {
        val style = map.style ?: return
        if (!style.isFullyLoaded) return
        val source = style.getSourceAs<GeoJsonSource>(HISTORY_SOURCE_ID) ?: return

        val validPoints = points.filter { isValidCoordinate(it.latitude, it.longitude) }
        val deduped = ArrayList<Point>(validPoints.size)
        var prevLat = Double.NaN
        var prevLng = Double.NaN
        for (p in validPoints) {
            if (prevLat.isNaN() ||
                abs(p.latitude - prevLat) >= 1e-6 ||
                abs(p.longitude - prevLng) >= 1e-6
            ) {
                deduped.add(Point.fromLngLat(p.longitude, p.latitude))
                prevLat = p.latitude
                prevLng = p.longitude
            }
        }

        runCatching {
            if (deduped.size < 2) {
                source.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
            } else {
                val lineFeature = Feature.fromGeometry(LineString.fromLngLats(deduped))
                source.setGeoJson(FeatureCollection.fromFeatures(listOf(lineFeature)))
            }
        }
    }

    fun updateSafePlaces(map: MapLibreMap, places: List<SafePlace>) {
        val style = map.style ?: return
        if (!style.isFullyLoaded) return
        val polySource = style.getSourceAs<GeoJsonSource>(PLACES_POLYGON_SOURCE_ID) ?: return
        val pointSource = style.getSourceAs<GeoJsonSource>(PLACES_POINT_SOURCE_ID) ?: return

        val validPlaces = places.filter {
            isValidCoordinate(it.latitude, it.longitude) &&
                it.radiusMeters.isFinite() &&
                it.radiusMeters > 0f
        }

        val activePlaceKeys = validPlaces.map { p ->
            p.placeId.trim().ifBlank { "${p.name.trim()}_${p.latitude}_${p.longitude}" }
        }.toSet()

        val staleKeys = placeLabelSignatureCache.keys.filter { it !in activePlaceKeys }
        for (staleKey in staleKeys) {
            runCatching { style.removeImage("place-label-$staleKey") }
            placeLabelSignatureCache.remove(staleKey)
        }

        val polygonFeatures = ArrayList<Feature>(validPlaces.size)
        val pointFeatures = ArrayList<Feature>(validPlaces.size)

        for (place in validPlaces) {
            val radiusClamped = place.radiusMeters.coerceIn(30f, 10_000f)
            val polygon = createGeodesicCirclePolygon(
                centerLat = place.latitude,
                centerLng = place.longitude,
                radiusMeters = radiusClamped.toDouble(),
                steps = 48
            )
            polygonFeatures.add(Feature.fromGeometry(polygon))

            val placeKey = place.placeId.trim().ifBlank { "${place.name.trim()}_${place.latitude}_${place.longitude}" }
            val cleanName = place.name.trim().ifBlank { "Zon" }.take(18)
            val labelText = "$cleanName • ${radiusClamped.roundToInt()}m"
            val labelIconId = "place-label-$placeKey"

            if (placeLabelSignatureCache[placeKey] != labelText) {
                val bitmap = createPlaceLabelBitmap(labelText)
                runCatching {
                    style.addImage(labelIconId, bitmap)
                    placeLabelSignatureCache[placeKey] = labelText
                }
            }

            pointFeatures.add(
                Feature.fromGeometry(Point.fromLngLat(place.longitude, place.latitude)).apply {
                    addStringProperty("placeId", placeKey)
                    addStringProperty("labelIconId", labelIconId)
                }
            )
        }

        runCatching {
            polySource.setGeoJson(FeatureCollection.fromFeatures(polygonFeatures))
            pointSource.setGeoJson(FeatureCollection.fromFeatures(pointFeatures))
        }
    }

    fun updateMembers(
        map: MapLibreMap,
        members: List<DecryptedMemberLocation>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val style = map.style ?: return
        if (!style.isFullyLoaded) return
        val source = style.getSourceAs<GeoJsonSource>(MEMBERS_SOURCE_ID) ?: return

        val validMembers = members.filter {
            it.uid.isNotBlank() && isValidCoordinate(it.latitude, it.longitude)
        }

        val activeUids = validMembers.map { it.uid }.toSet()
        val staleUids = badgeSignatureCache.keys.filter { it !in activeUids }
        for (staleUid in staleUids) {
            runCatching { style.removeImage("member-pin-$staleUid") }
            badgeSignatureCache.remove(staleUid)
        }

        val features = validMembers.map { m ->
            val isWaiting = m.updatedAt <= 0L
            val isOffline = !isWaiting && (nowMs - m.updatedAt) >= OFFLINE_THRESHOLD_MS
            val isMoving = !isOffline && !isWaiting && m.speedKmh >= 5f
            val safeBattery = m.batteryLevel.coerceIn(0, 100)

            val cleanName = m.name.trim().ifBlank { "Ahli" }
            val firstName = cleanName
                .split(Regex("\\s+"))
                .firstOrNull()
                .orEmpty()
                .ifBlank { "Ahli" }
                .take(14)
            val initial = cleanName.take(1).uppercase().ifBlank { "?" }

            val statusMode = when {
                isWaiting -> STATUS_WAITING
                isOffline -> STATUS_OFFLINE
                isMoving -> STATUS_MOVING
                else -> STATUS_ACTIVE
            }

            val label = when (statusMode) {
                STATUS_OFFLINE -> "$firstName • Luar talian"
                STATUS_WAITING -> "$firstName • Menunggu"
                STATUS_MOVING -> "$firstName • ${m.speedKmh.roundToInt()} km/j"
                else -> "$firstName • $safeBattery%"
            }

            val iconId = "member-pin-${m.uid}"
            val signature = "$initial|$label|$statusMode"

            if (badgeSignatureCache[m.uid] != signature) {
                val bitmap = createBadgeBitmap(
                    initial = initial,
                    label = label,
                    statusMode = statusMode
                )
                runCatching {
                    style.addImage(iconId, bitmap)
                    badgeSignatureCache[m.uid] = signature
                }
            }

            Feature.fromGeometry(Point.fromLngLat(m.longitude, m.latitude)).apply {
                addStringProperty("uid", m.uid)
                addStringProperty("iconId", iconId)
            }
        }

        runCatching {
            source.setGeoJson(FeatureCollection.fromFeatures(features))
        }
    }

    private fun createGeodesicCirclePolygon(
        centerLat: Double,
        centerLng: Double,
        radiusMeters: Double,
        steps: Int = 48
    ): Polygon {
        val latRad = Math.toRadians(centerLat)
        val cosLat = cos(latRad).coerceAtLeast(0.01)
        val dLat = Math.toDegrees(radiusMeters / EARTH_RADIUS_METERS)
        val dLng = Math.toDegrees(radiusMeters / (EARTH_RADIUS_METERS * cosLat))

        val ring = ArrayList<Point>(steps + 1)
        for (i in 0 until steps) {
            val angle = (2.0 * PI * i) / steps
            val ptLat = (centerLat + dLat * sin(angle)).coerceIn(-89.9, 89.9)
            val ptLng = (centerLng + dLng * cos(angle)).coerceIn(-180.0, 180.0)
            ring.add(Point.fromLngLat(ptLng, ptLat))
        }
        ring.add(ring.first())
        return Polygon.fromLngLats(listOf(ring))
    }

    private fun createPlaceLabelBitmap(label: String): Bitmap {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val textWidth = textPaint.measureText(label)
        val pillWidth = (textWidth + 32f).coerceIn(96f, 420f)
        val pillHeight = 42f
        val totalWidth = (pillWidth + 8f).toInt()
        val totalHeight = (pillHeight + 8f).toInt()

        val bitmap = Bitmap.createBitmap(totalWidth, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 27, 94, 32)
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val rect = RectF(4f, 4f, 4f + pillWidth, 4f + pillHeight)
        canvas.drawRoundRect(rect, 21f, 21f, bgPaint)
        canvas.drawRoundRect(rect, 21f, 21f, strokePaint)

        val textY = 4f + pillHeight / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        val centerX = totalWidth / 2f
        canvas.drawText(label, centerX - textWidth / 2f, textY, textPaint)
        return bitmap
    }

    private fun createBadgeBitmap(initial: String, label: String, statusMode: Int): Bitmap {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 32f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        val textWidth = textPaint.measureText(label)
        val pillWidth = (textWidth + 44f).coerceIn(150f, 520f)
        val pillHeight = 52f
        val circleRadius = 38f
        val totalWidth = pillWidth.toInt().coerceAtLeast(160)
        val totalHeight = (pillHeight + 10f + circleRadius * 2f + 16f).toInt()

        val bitmap = Bitmap.createBitmap(totalWidth, totalHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val centerX = totalWidth / 2f

        val badgeColor = when (statusMode) {
            STATUS_MOVING -> Color.parseColor("#2E7D32")
            STATUS_OFFLINE -> Color.parseColor("#E65100")
            STATUS_WAITING -> Color.parseColor("#546E7A")
            else -> Color.parseColor("#0D47A1")
        }
        val avatarColor = when (statusMode) {
            STATUS_MOVING -> Color.parseColor("#388E3C")
            STATUS_OFFLINE -> Color.parseColor("#F57C00")
            STATUS_WAITING -> Color.parseColor("#78909C")
            else -> Color.parseColor("#1976D2")
        }
        val anchorDotColor = when (statusMode) {
            STATUS_OFFLINE -> Color.parseColor("#FF9800")
            STATUS_WAITING -> Color.parseColor("#90A4AE")
            else -> Color.parseColor("#D32F2F")
        }

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = badgeColor }
        val pillRect = RectF(centerX - pillWidth / 2f, 4f, centerX + pillWidth / 2f, 4f + pillHeight)
        canvas.drawRoundRect(pillRect, 26f, 26f, pillPaint)

        val textY = 4f + pillHeight / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, centerX - textWidth / 2f, textY, textPaint)

        val circleCenterY = 4f + pillHeight + 10f + circleRadius
        val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = avatarColor }
        canvas.drawCircle(centerX, circleCenterY, circleRadius, whitePaint)
        canvas.drawCircle(centerX, circleCenterY, circleRadius - 5f, avatarPaint)

        val initPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val initY = circleCenterY - (initPaint.descent() + initPaint.ascent()) / 2f
        canvas.drawText(initial, centerX - initPaint.measureText(initial) / 2f, initY, initPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = anchorDotColor }
        canvas.drawCircle(centerX, totalHeight - 8f, 7f, dotPaint)

        return bitmap
    }
}
