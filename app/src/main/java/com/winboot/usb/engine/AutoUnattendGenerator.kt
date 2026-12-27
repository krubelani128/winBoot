package com.winboot.usb.engine

import com.winboot.usb.model.Win11BypassOptions

/**
 * Generates a Windows 11 autounattend.xml answer file that applies user-selected
 * setup bypasses (TPM/SecureBoot/RAM, local account OOBE bypass, privacy defaults).
 */
object AutoUnattendGenerator {

    fun generate(options: Win11BypassOptions): String {
        val safeAccount = sanitizeXml(options.localAccountName.ifBlank { "Admin" })
        val peCommands = buildString {
            var order = 1
            if (options.bypassTpmSecureBootRam) {
                val keys = listOf(
                    "BypassTPMCheck",
                    "BypassSecureBootCheck",
                    "BypassRAMCheck",
                    "BypassCPUCheck",
                    "BypassStorageCheck"
                )
                for (key in keys) {
                    appendLine(
                        """                    <RunSynchronousCommand wcm:action="add">
                        <Order>$order</Order>
                        <Path>reg add HKLM\SYSTEM\Setup\LabConfig /v $key /t REG_DWORD /d 1 /f</Path>
                    </RunSynchronousCommand>"""
                    )
                    order++
                }
            }
            if (options.disableBitLocker) {
                appendLine(
                    """                    <RunSynchronousCommand wcm:action="add">
                        <Order>$order</Order>
                        <Path>reg add HKLM\SYSTEM\CurrentControlSet\Control\BitLocker /v PreventDeviceEncryption /t REG_DWORD /d 1 /f</Path>
                    </RunSynchronousCommand>"""
                )
            }
        }

        val specializeCommands = buildString {
            var order = 1
            if (options.bypassMicrosoftAccount || options.skipWirelessSetup) {
                appendLine(
                    """            <RunSynchronousCommand wcm:action="add">
                <Order>$order</Order>
                <Path>reg add HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\OOBE /v BypassNRO /t REG_DWORD /d 1 /f</Path>
            </RunSynchronousCommand>"""
                )
                order++
            }
            if (options.disableBitLocker) {
                appendLine(
                    """            <RunSynchronousCommand wcm:action="add">
                <Order>$order</Order>
                <Path>reg add HKLM\SYSTEM\CurrentControlSet\Control\BitLocker /v PreventDeviceEncryption /t REG_DWORD /d 1 /f</Path>
            </RunSynchronousCommand>"""
                )
            }
        }

        val hideWireless = options.bypassMicrosoftAccount || options.skipWirelessSetup
        val oobeProtectPc = if (options.disablePrivacyPrompts) "3" else "1"
        val userAccountsBlock = if (options.bypassMicrosoftAccount) {
            """            <UserAccounts>
                <LocalAccounts>
                    <LocalAccount wcm:action="add">
                        <Name>$safeAccount</Name>
                        <DisplayName>$safeAccount</DisplayName>
                        <Group>Administrators</Group>
                        <Password>
                            <Value></Value>
                            <PlainText>true</PlainText>
                        </Password>
                    </LocalAccount>
                </LocalAccounts>
            </UserAccounts>"""
        } else {
            ""
        }

        return """<?xml version="1.0" encoding="utf-8"?>
<unattend xmlns="urn:schemas-microsoft-com:unattend">
    <settings pass="windowsPE">
        <component name="Microsoft-Windows-Setup" processorArchitecture="amd64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
            <RunSynchronous>
$peCommands            </RunSynchronous>
        </component>
    </settings>
    <settings pass="specialize">
        <component name="Microsoft-Windows-Deployment" processorArchitecture="amd64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
            <RunSynchronous>
$specializeCommands            </RunSynchronous>
        </component>
    </settings>
    <settings pass="oobeSystem">
        <component name="Microsoft-Windows-Shell-Setup" processorArchitecture="amd64" publicKeyToken="31bf3856ad364e35" language="neutral" versionScope="nonSxS" xmlns:wcm="http://schemas.microsoft.com/WMIConfig/2002/State">
            <OOBE>
                <HideEULAPage>false</HideEULAPage>
                <HideOnlineAccountScreens>${options.bypassMicrosoftAccount}</HideOnlineAccountScreens>
                <HideWirelessSetupInOOBE>$hideWireless</HideWirelessSetupInOOBE>
                <ProtectYourPC>$oobeProtectPc</ProtectYourPC>
            </OOBE>
$userAccountsBlock
        </component>
    </settings>
</unattend>
""".trimIndent()
    }

    private fun sanitizeXml(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}
