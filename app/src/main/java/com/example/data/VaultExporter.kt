package com.example.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import com.example.model.VaultAccount
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object VaultExporter {
    data class ExportResult(
        val success: Boolean,
        val filePathLabel: String = "",
        val error: String? = null,
    )

    fun exportAccountsXlsx(context: Context, accounts: List<VaultAccount>): ExportResult {
        if (accounts.isEmpty()) {
            return ExportResult(success = false, error = "No saved vault accounts to export.")
        }
        return runCatching {
            val bytes = buildAccountsXlsxBytes(accounts)
            saveBytes(context, bytes, "meta_vault.xlsx")
        }.getOrElse { err ->
            ExportResult(success = false, error = err.message ?: "Failed to build XLSX")
        }
    }

    private fun buildAccountsXlsxBytes(accounts: List<VaultAccount>): ByteArray {
        val header = listOf(
            "#", "Phone Number", "Password", "2FA Key",
            "Initial Gmail", "Temp Mail", "Username", "Country", "Created At"
        )
        val rows = buildList {
            add(header)
            accounts.forEachIndexed { idx, acc ->
                add(
                    listOf(
                        (idx + 1).toString(),
                        acc.phone,
                        acc.password,
                        acc.twoFaKey,
                        acc.initialGmail,
                        acc.email,
                        acc.username,
                        acc.country.ifBlank { "US" },
                        acc.createdAt,
                    )
                )
            }
        }

        val sheetXml = buildWorksheetXml(rows)
        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/></Types>"""
        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"""
        val workbookXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Meta Vault" sheetId="1" r:id="rId1"/></sheets></workbook>"""
        val workbookRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>"""
        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/></cellXfs></styleSheet>"""

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            addEntry("[Content_Types].xml", contentTypes)
            addEntry("_rels/.rels", rootRels)
            addEntry("xl/workbook.xml", workbookXml)
            addEntry("xl/_rels/workbook.xml.rels", workbookRels)
            addEntry("xl/styles.xml", stylesXml)
            addEntry("xl/worksheets/sheet1.xml", sheetXml)
        }
        return baos.toByteArray()
    }

    private fun buildWorksheetXml(rows: List<List<String>>): String {
        fun colLetters(idx: Int): String {
            var n = idx + 1
            val sb = StringBuilder()
            while (n > 0) {
                val rem = (n - 1) % 26
                sb.insert(0, ('A'.code + rem).toChar())
                n = (n - 1) / 26
            }
            return sb.toString()
        }

        fun xmlEscape(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        val rowXml = rows.mapIndexed { rIdx, row ->
            val rowNum = rIdx + 1
            val cells = row.mapIndexed { cIdx, cell ->
                val ref = "${colLetters(cIdx)}$rowNum"
                val styleAttr = if (rIdx == 0) """ s="1"""" else ""
                if (rIdx > 0 && cIdx == 0) {
                    """<c r="$ref"><v>$cell</v></c>"""
                } else {
                    """<c r="$ref" t="inlineStr"$styleAttr><is><t xml:space="preserve">${xmlEscape(cell)}</t></is></c>"""
                }
            }.joinToString("")
            """<row r="$rowNum">$cells</row>"""
        }.joinToString("")

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols><col min="1" max="1" width="6" customWidth="1"/><col min="2" max="2" width="18" customWidth="1"/><col min="3" max="3" width="18" customWidth="1"/><col min="4" max="4" width="38" customWidth="1"/><col min="5" max="5" width="28" customWidth="1"/><col min="6" max="6" width="28" customWidth="1"/><col min="7" max="7" width="18" customWidth="1"/><col min="8" max="8" width="10" customWidth="1"/><col min="9" max="9" width="24" customWidth="1"/></cols><sheetData>$rowXml</sheetData></worksheet>"""
    }

    fun saveBase64DataUrl(context: Context, dataUrl: String, fileName: String = "meta_vault.xlsx"): ExportResult {
        return runCatching {
            val commaIdx = dataUrl.indexOf(',')
            val b64 = if (commaIdx >= 0) dataUrl.substring(commaIdx + 1) else dataUrl
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            saveBytes(context, bytes, fileName)
        }.getOrElse { err ->
            ExportResult(success = false, error = err.message ?: "Failed to decode XLSX")
        }
    }

    fun saveBytes(context: Context, bytes: ByteArray, fileName: String = "meta_vault.xlsx"): ExportResult {
        val safeName = fileName.ifBlank { "meta_vault.xlsx" }
        val mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

        // Always keep an app-local copy as well
        val localDir = File(context.filesDir, "vault").apply { mkdirs() }
        val localFile = File(localDir, safeName)
        FileOutputStream(localFile).use { it.write(bytes) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            // Remove previous file with same display name in Downloads if owned by this app
            runCatching {
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                    arrayOf(safeName)
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return ExportResult(
                    success = true,
                    filePathLabel = "Downloads/$safeName",
                )
            }
        }

        val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: localDir
        fallbackDir.mkdirs()
        val outFile = File(fallbackDir, safeName)
        FileOutputStream(outFile).use { it.write(bytes) }
        return ExportResult(
            success = true,
            filePathLabel = outFile.absolutePath,
        )
    }
}
