import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

import PageEnum 1.0
import Style 1.0

import "./"
import "../Controls2"
import "../Controls2/TextTypes"
import "../Config"

PageType {
    id: root

    readonly property bool isAndroid: Qt.platform.os === "android"
    readonly property bool isAnySplitTunnelingEnabled: IpSplitTunnelingController.isSplitTunnelingEnabled || AppSplitTunnelingController.isSplitTunnelingEnabled

    Component.onCompleted: {
        if (root.isAndroid) {
            SettingsController.requestOsLockdownStatus()
        }
    }

    FlickableType {
        id: flickable

        anchors.top: parent.top

        contentHeight: content.implicitHeight

        ColumnLayout {
            id: content

            anchors.top: parent.top
            anchors.left: parent.left
            anchors.right: parent.right

            spacing: 0

            NavigationBarType {
                id: navigationBar

                Layout.fillWidth: true

                title: qsTr("KillSwitch")
            }

            ColumnLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16

                spacing: 8

                Rectangle {
                    id: activeBlockBanner

                    Layout.fillWidth: true
                    Layout.bottomMargin: 8

                    visible: root.isAndroid && SettingsController.isKillSwitchBlocking
                    implicitHeight: activeBlockRow.implicitHeight + 24

                    radius: 16
                    color: Qt.alpha(AmneziaStyle.color.statusDestructive, 0.14)
                    border.width: 1
                    border.color: AmneziaStyle.color.statusDestructive

                    RowLayout {
                        id: activeBlockRow

                        anchors.fill: parent
                        anchors.margins: 12

                        spacing: 12

                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 2

                            BodyTextType {
                                Layout.fillWidth: true
                                text: qsTr("Internet blocked by KillSwitch")
                                color: AmneziaStyle.color.statusDestructive
                            }

                            SmallTextType {
                                Layout.fillWidth: true
                                text: qsTr("Reconnect VPN or tap Unblock to restore network access")
                                color: AmneziaStyle.color.textSecondary
                            }
                        }

                        ButtonType {
                            variant: ButtonType.Destructive
                            size: ButtonType.Small
                            text: qsTr("Unblock")

                            onClicked: {
                                SettingsController.disableKillSwitchBlock()
                            }
                        }
                    }
                }

                ListItemType {
                    Layout.fillWidth: true

                    visible: GC.isDesktop() || root.isAndroid
                    enabled: root.isAndroid || !ConnectionController.isConnected

                    text: qsTr("KillSwitch")

                    onClicked: {
                        killSwitchSwitch.toggle()
                        killSwitchSwitch.toggled()
                    }

                    SwitchType {
                        id: killSwitchSwitch

                        focusPolicy: Qt.NoFocus

                        checked: SettingsController.isKillSwitchEnabled

                        onToggled: {
                            if (root.isAndroid || !ConnectionController.isConnected) {
                                SettingsController.isKillSwitchEnabled = checked
                            } else {
                                PageController.showNotificationMessage(qsTr("KillSwitch settings cannot be changed during an active connection"))
                                killSwitchSwitch.checked = SettingsController.isKillSwitchEnabled
                            }
                        }
                    }
                }

                BodyTextType {
                    Layout.fillWidth: true

                    text: root.isAndroid
                          ? qsTr("Blocks traffic through a local VPN filter when the connection drops or disconnects, while keeping Split Tunneling working. For protection across app crashes, force-stops, or reboots, also enable Android System Lockdown below.")
                          : qsTr("Enable to ensure network traffic goes through a secure VPN tunnel, preventing accidental exposure of your IP and DNS queries if the connection drops")
                    color: AmneziaStyle.color.textSecondary
                }
            }

            ColumnLayout {
                Layout.fillWidth: true
                Layout.topMargin: 24
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                Layout.bottomMargin: 24 + PageController.safeAreaBottomMargin

                spacing: 24

                ColumnLayout {
                    Layout.fillWidth: true

                    spacing: 0

                    RadioItemType {
                        id: softKillSwitch

                        Layout.fillWidth: true

                        enabled: SettingsController.isKillSwitchEnabled && (root.isAndroid || !ConnectionController.isConnected)
                        checked: !SettingsController.strictKillSwitchEnabled

                        text: qsTr("Soft KillSwitch")
                        subtitle: qsTr("Internet access is blocked if the VPN disconnects unexpectedly")

                        onClicked: function() {
                            SettingsController.strictKillSwitchEnabled = false
                        }
                    }

                    RadioItemType {
                        id: strictKillSwitch

                        Layout.fillWidth: true

                        visible: root.isAndroid
                        enabled: root.isAndroid && SettingsController.isKillSwitchEnabled
                        checked: SettingsController.strictKillSwitchEnabled
                        showSeparator: false

                        text: qsTr("Strict KillSwitch")
                        subtitle: qsTr("Internet connection is blocked even when VPN is turned off manually or hasn't started")

                        onClicked: function() {
                            if (SettingsController.strictKillSwitchEnabled) {
                                return
                            }
                            var headerText = qsTr("Just a little heads-up")
                            var descriptionText = qsTr("If the VPN disconnects or drops while Strict KillSwitch is enabled, internet access will be blocked. To restore access, reconnect VPN or disable/change the KillSwitch.")
                            var yesButtonText = qsTr("Continue")
                            var noButtonText = qsTr("Cancel")

                            var yesButtonFunction = function() {
                                SettingsController.strictKillSwitchEnabled = true
                            }
                            var noButtonFunction = function() {
                            }

                            Dialogs.askQuestion(headerText, descriptionText, yesButtonText, noButtonText, yesButtonFunction, noButtonFunction)
                        }
                    }
                }

                ColumnLayout {
                    id: androidSystemLockdownSection

                    Layout.fillWidth: true
                    visible: root.isAndroid

                    spacing: 12

                    H3TextType {
                        Layout.fillWidth: true
                        text: qsTr("Android System Lockdown")
                    }

                    Rectangle {
                        Layout.fillWidth: true
                        implicitHeight: lockdownCardColumn.implicitHeight + 32

                        radius: 16
                        color: AmneziaStyle.color.bgSurface
                        border.width: 1
                        border.color: AmneziaStyle.color.borderFaint

                        ColumnLayout {
                            id: lockdownCardColumn

                            anchors.fill: parent
                            anchors.margins: 16

                            spacing: 12

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8

                                BodyTextType {
                                    Layout.fillWidth: true
                                    text: qsTr("Always-on VPN")
                                    color: AmneziaStyle.color.textPrimary
                                }

                                StatusBadgeType {
                                    dot: SettingsController.hasOsLockdownStatus
                                    variant: !SettingsController.hasOsLockdownStatus
                                             ? StatusBadgeType.Neutral
                                             : (SettingsController.isOsAlwaysOnVpnEnabled ? StatusBadgeType.Success : StatusBadgeType.Neutral)
                                    text: !SettingsController.hasOsLockdownStatus
                                          ? qsTr("Connect once to check")
                                          : (SettingsController.isOsAlwaysOnVpnEnabled ? qsTr("Enabled") : qsTr("Disabled"))
                                }
                            }

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8

                                BodyTextType {
                                    Layout.fillWidth: true
                                    text: qsTr("Block connections without VPN")
                                    color: AmneziaStyle.color.textPrimary
                                }

                                StatusBadgeType {
                                    dot: SettingsController.hasOsLockdownStatus
                                    variant: !SettingsController.hasOsLockdownStatus
                                             ? StatusBadgeType.Neutral
                                             : (SettingsController.isOsLockdownEnabled ? StatusBadgeType.Success : StatusBadgeType.Neutral)
                                    text: !SettingsController.hasOsLockdownStatus
                                          ? qsTr("Connect once to check")
                                          : (SettingsController.isOsLockdownEnabled ? qsTr("Enabled") : qsTr("Disabled"))
                                }
                            }

                            ButtonType {
                                Layout.fillWidth: true
                                Layout.topMargin: 4

                                variant: ButtonType.Secondary
                                size: ButtonType.Medium
                                text: qsTr("Open Android VPN Settings")

                                onClicked: {
                                    SettingsController.openVpnSettings()
                                }
                            }
                        }
                    }

                    Rectangle {
                        id: splitTunnelLockdownWarning

                        Layout.fillWidth: true
                        visible: SettingsController.isOsLockdownEnabled && root.isAnySplitTunnelingEnabled
                        implicitHeight: warningText.implicitHeight + 24

                        radius: 12
                        color: Qt.alpha(AmneziaStyle.color.statusWarning, 0.12)
                        border.width: 1
                        border.color: AmneziaStyle.color.statusWarning

                        SmallTextType {
                            id: warningText

                            anchors.fill: parent
                            anchors.margins: 12

                            text: qsTr("Android's \"Block connections without VPN\" blocks excluded apps and split-tunnel/LAN routes. Disable it in Android VPN Settings if you use Split Tunneling.")
                            color: AmneziaStyle.color.textPrimary
                        }
                    }

                    SmallTextType {
                        Layout.fillWidth: true

                        text: qsTr("Note: AmneziaVPN runs separate Android VPN services for WireGuard/AmneziaWG, OpenVPN, and Xray. Android's Always-on VPN binds to one protocol service at a time — if you switch protocol families, update Always-on VPN in Android VPN Settings.")
                        color: AmneziaStyle.color.textTertiary
                    }
                }

                ListItemType {
                    id: dnsExceptionsButton

                    Layout.fillWidth: true

                    visible: GC.isDesktop()
                    showSeparator: false
                    text: qsTr("DNS Exceptions")
                    subtitle: qsTr("DNS servers listed here will remain accessible when KillSwitch is active.")
                    trailingIconSource: "qrc:/images/controls/chevron-right.svg"

                    onClicked: {
                        PageController.goToPage(PageEnum.PageSettingsKillSwitchExceptions)
                    }
                }
            }
        }
    }
}
