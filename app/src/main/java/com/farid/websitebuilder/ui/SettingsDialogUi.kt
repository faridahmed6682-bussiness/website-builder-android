package com.farid.websitebuilder.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.BuildConfig
import com.farid.websitebuilder.R

/**
 * Callbacks wired by MainActivity so every tile and row inside Settings
 * launches a real screen or dialog with zero dead-end items.
 */
data class SettingsActions(
    val preApproveEditsOn: Boolean,
    val privacyLockEnabled: Boolean = false,
    val onApiKeys: () -> Unit,
    val onConnectors: () -> Unit,
    val onAssistantPicture: () -> Unit,
    val onAssistantIdentity: () -> Unit,
    val onPermissions: () -> Unit,
    val onFreeModelLanes: () -> Unit,
    val onApiHealthCheck: () -> Unit,
    val onTheme: () -> Unit,
    val onNotifications: () -> Unit,
    val onAppSettings: () -> Unit,
    val onAdPrivacy: () -> Unit,
    val onTogglePreApproveEdits: () -> Unit,
    val onBroadcast: () -> Unit,
    val onNotes: () -> Unit,
    val onPrivacyLock: () -> Unit,
    val onBackup: () -> Unit,
    val onAccounts: () -> Unit,
)

/**
 * Styled card-based Settings sheet using Material vector icons and the
 * dark palette tokens (#0B0F14 background, #161B22 outer card, #1D242E
 * group cards, #252C36 borders, #3B82F6 royal blue primary, #10B981
 * emerald badge, and 12dp tinted quick-action icon boxes).
 */
object SettingsDialogUi {

    fun show(activity: Activity, actions: SettingsActions): AlertDialog {
        fun dp(value: Int): Int =
            (value * activity.resources.displayMetrics.density).toInt()

        fun color(resId: Int): Int = ContextCompat.getColor(activity, resId)

        fun iconBox(iconRes: Int, iconColorRes: Int, iconBoxRes: Int): View {
            val wrap = LinearLayout(activity).apply {
                gravity = Gravity.CENTER
                background = ContextCompat.getDrawable(activity, iconBoxRes)
            }
            wrap.addView(
                ImageView(activity).apply {
                    setImageResource(iconRes)
                    setColorFilter(color(iconColorRes))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(19), dp(19)),
            )
            return wrap
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
        }

        lateinit var dialog: AlertDialog

        // Header: Title + ∞ Unlimited badge + 48dp Close icon
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleWrap.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.settings)
                textSize = 20f
                setTextColor(color(R.color.text_primary))
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        titleWrap.addView(
            TextView(activity).apply {
                text = "∞ Unlimited"
                textSize = 11f
                setTextColor(color(R.color.badge_unlimited_text))
                setTypeface(typeface, Typeface.BOLD)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_badge_unlimited)
                setPadding(dp(10), dp(3), dp(10), dp(3))
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) },
        )
        header.addView(
            titleWrap,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val closeIcon = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(color(R.color.text_secondary))
            background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
            contentDescription = activity.getString(R.string.close)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(closeIcon, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header)

        // Scrollable content body
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(8))
        }

        fun sectionHeader(text: String) {
            body.addView(
                TextView(activity).apply {
                    this.text = text
                    textSize = 11f
                    letterSpacing = 0.06f
                    setTextColor(color(R.color.text_secondary))
                    setTypeface(typeface, Typeface.BOLD)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(6)
                    leftMargin = dp(4)
                },
            )
        }

        fun quickTile(
            iconRes: Int,
            iconColorRes: Int,
            iconBoxRes: Int,
            label: String,
            onClick: () -> Unit,
        ): View {
            val tile = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_quick_action_tile)
                minimumHeight = dp(52)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            tile.addView(
                iconBox(iconRes, iconColorRes, iconBoxRes),
                LinearLayout.LayoutParams(dp(34), dp(34)),
            )
            tile.addView(
                TextView(activity).apply {
                    text = label
                    textSize = 12f
                    setTextColor(color(R.color.text_primary))
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                },
            )
            return tile
        }

        fun quickRow(left: View, right: View) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(
                left,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                },
            )
            row.addView(
                right,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                },
            )
            body.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) },
            )
        }

        // Quick Actions 2x3 grid with Material vector icons
        quickRow(
            quickTile(R.drawable.ic_accounts, R.color.quick_accounts_icon, R.drawable.bg_icon_box_accounts, "Accounts", actions.onAccounts),
            quickTile(R.drawable.ic_prompts, R.color.quick_prompts_icon, R.drawable.bg_icon_box_prompts, "Prompts", actions.onNotes),
        )
        quickRow(
            quickTile(R.drawable.ic_broadcast, R.color.quick_broadcast_icon, R.drawable.bg_icon_box_broadcast, "Broadcast", actions.onBroadcast),
            quickTile(R.drawable.ic_compare, R.color.quick_compare_icon, R.drawable.bg_icon_box_compare, "Compare", actions.onBroadcast),
        )
        quickRow(
            quickTile(R.drawable.ic_theme, R.color.quick_themes_icon, R.drawable.bg_icon_box_themes, "Themes", actions.onTheme),
            quickTile(R.drawable.ic_lock, R.color.quick_privacy_icon, R.drawable.bg_icon_box_privacy, activity.getString(R.string.privacy_lock), actions.onPrivacyLock),
        )

        fun groupCard(vararg rows: View) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_settings_group_card)
            }
            rows.forEachIndexed { index, row ->
                card.addView(row)
                if (index < rows.lastIndex) {
                    card.addView(
                        View(activity).apply { setBackgroundColor(color(R.color.card_border)) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                            marginStart = dp(56)
                        },
                    )
                }
            }
            body.addView(
                card,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        fun settingRow(
            iconRes: Int,
            iconColorRes: Int,
            iconBoxRes: Int,
            title: String,
            subtitle: String,
            badgeText: String? = null,
            badgeActive: Boolean = false,
            onClick: () -> Unit,
        ): View {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                contentDescription = title
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            row.addView(
                iconBox(iconRes, iconColorRes, iconBoxRes),
                LinearLayout.LayoutParams(dp(34), dp(34)),
            )

            val labels = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            labels.addView(
                TextView(activity).apply {
                    text = title
                    textSize = 14f
                    setTextColor(color(R.color.text_primary))
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            labels.addView(
                TextView(activity).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(color(R.color.text_secondary))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            row.addView(
                labels,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(10)
                    marginEnd = dp(8)
                },
            )

            if (badgeText != null) {
                row.addView(
                    TextView(activity).apply {
                        text = badgeText
                        textSize = 11f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(
                            color(if (badgeActive) R.color.badge_unlimited_text else R.color.pill_secondary_count),
                        )
                        background = ContextCompat.getDrawable(
                            activity,
                            if (badgeActive) R.drawable.bg_badge_unlimited else R.drawable.bg_pill_secondary,
                        )
                        setPadding(dp(10), dp(3), dp(10), dp(3))
                    },
                )
            } else {
                row.addView(
                    ImageView(activity).apply {
                        setImageResource(R.drawable.ic_chevron_right)
                        setColorFilter(color(R.color.text_secondary))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(dp(18), dp(18)),
                )
            }
            return row
        }

        val googleOAuthId = BuildConfig.GOOGLE_OAUTH_CLIENT_ID.trim()
        val googleOAuthReady = googleOAuthId.isNotEmpty() &&
            !googleOAuthId.contains("placeholder", ignoreCase = true) &&
            !googleOAuthId.startsWith("REPLACE", ignoreCase = true)
        val connectorsSubtitle = if (googleOAuthReady) {
            "GitHub, Gmail, Calendar & Drive"
        } else {
            "GitHub ready · Google OAuth not configured in this build"
        }

        sectionHeader("AI & CONNECTIONS")
        groupCard(
            settingRow(
                R.drawable.ic_key,
                R.color.quick_accounts_icon,
                R.drawable.bg_icon_box_accounts,
                "API keys",
                "Manage provider keys and models",
                onClick = actions.onApiKeys,
            ),
            settingRow(
                R.drawable.ic_connector,
                R.color.quick_broadcast_icon,
                R.drawable.bg_icon_box_broadcast,
                "Connectors",
                connectorsSubtitle,
                badgeText = if (googleOAuthReady) null else "INFO",
                badgeActive = false,
                onClick = actions.onConnectors,
            ),
            settingRow(
                R.drawable.ic_bolt,
                R.color.quick_prompts_icon,
                R.drawable.bg_icon_box_prompts,
                "Free model lanes",
                "Configure keyless fallback models",
                onClick = actions.onFreeModelLanes,
            ),
            settingRow(
                R.drawable.ic_health,
                R.color.quick_compare_icon,
                R.drawable.bg_icon_box_compare,
                "API health check",
                "Test active provider connections",
                onClick = actions.onApiHealthCheck,
            ),
        )

        sectionHeader("ASSISTANT & SAFETY")
        groupCard(
            settingRow(
                R.drawable.ic_accounts,
                R.color.quick_accounts_icon,
                R.drawable.bg_icon_box_accounts,
                "Assistant picture",
                "Change header avatar photo",
                onClick = actions.onAssistantPicture,
            ),
            settingRow(
                R.drawable.ic_sparkle,
                R.color.quick_broadcast_icon,
                R.drawable.bg_icon_box_broadcast,
                "Name & identity",
                "Customize assistant persona",
                onClick = actions.onAssistantIdentity,
            ),
            settingRow(
                R.drawable.ic_shield,
                R.color.quick_compare_icon,
                R.drawable.bg_icon_box_compare,
                "Permissions",
                "Review tool approval rules",
                onClick = actions.onPermissions,
            ),
            settingRow(
                R.drawable.ic_check_circle,
                if (actions.preApproveEditsOn) R.color.quick_prompts_icon else R.color.quick_privacy_icon,
                if (actions.preApproveEditsOn) R.drawable.bg_icon_box_prompts else R.drawable.bg_icon_box_privacy,
                "Pre-approve file edits",
                "Applies to your next message only",
                badgeText = if (actions.preApproveEditsOn) "ON" else "OFF",
                badgeActive = actions.preApproveEditsOn,
                onClick = actions.onTogglePreApproveEdits,
            ),
        )

        sectionHeader("DEVICE & PRIVACY")
        groupCard(
            settingRow(
                R.drawable.ic_lock,
                R.color.quick_privacy_icon,
                R.drawable.bg_icon_box_privacy,
                activity.getString(R.string.privacy_lock),
                "PIN and biometric app lock",
                badgeText = if (actions.privacyLockEnabled) "ON" else "OFF",
                badgeActive = actions.privacyLockEnabled,
                onClick = actions.onPrivacyLock,
            ),
            settingRow(
                R.drawable.ic_download,
                R.color.quick_accounts_icon,
                R.drawable.bg_icon_box_accounts,
                activity.getString(R.string.encrypted_backup),
                "Export or restore encrypted backup",
                onClick = actions.onBackup,
            ),
            settingRow(
                R.drawable.ic_bell,
                R.color.quick_prompts_icon,
                R.drawable.bg_icon_box_prompts,
                "Notification permission",
                "Alerts when builds finish",
                onClick = actions.onNotifications,
            ),
            settingRow(
                R.drawable.ic_settings,
                R.color.quick_themes_icon,
                R.drawable.bg_icon_box_themes,
                "App settings (phone)",
                "System permissions & storage",
                onClick = actions.onAppSettings,
            ),
            settingRow(
                R.drawable.ic_shield,
                R.color.quick_privacy_icon,
                R.drawable.bg_icon_box_privacy,
                "Ad privacy options",
                "Consent & privacy choices",
                onClick = actions.onAdPrivacy,
            ),
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        val closeButton = TextView(activity).apply {
            text = activity.getString(R.string.close)
            textSize = 14f
            setTextColor(color(R.color.pill_secondary_text))
            setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(
            closeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) },
        )

        dialog = AlertDialog.Builder(activity)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawableResource(R.drawable.bg_dialog_surface)
        dialog.show()
        return dialog
    }
}
