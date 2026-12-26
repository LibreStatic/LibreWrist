package io.openshm.patcher.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CatalogueTest {
    private val root = File(System.getProperty("shm.repoRoot"))
    private val catalogueBytes = File(root, "catalogue/catalogue.json").readBytes()
    private val signature = File(root, "catalogue/catalogue.json.sig").readBytes()
    private val pem = File(root, "catalogue/catalogue.pub").readText()

    @Test fun committedCatalogueVerifies() {
        assertTrue(CatalogueVerifier.verify(catalogueBytes, signature, pem))
    }

    @Test fun oneByteTamperFails() {
        val t = catalogueBytes.copyOf()
        t[100] = (t[100].toInt() xor 1).toByte()
        assertFalse(CatalogueVerifier.verify(t, signature, pem))
    }

    @Test fun malformedSignatureFailsClosed() {
        assertFalse(CatalogueVerifier.verify(catalogueBytes, ByteArray(0), pem))
        assertFalse(CatalogueVerifier.verify(catalogueBytes, ByteArray(71), pem))
        assertFalse(CatalogueVerifier.verify(catalogueBytes, signature.copyOf(40), pem))
        assertFalse(CatalogueVerifier.verify(catalogueBytes, signature, "not a key"))
    }

    @Test fun keyOnAnotherCurveIsRefused() {
        val gen = java.security.KeyPairGenerator.getInstance("EC")
        gen.initialize(java.security.spec.ECGenParameterSpec("secp384r1"))
        val pair = gen.generateKeyPair()
        val sig = java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private); update(catalogueBytes); sign()
        }
        // a valid signature, but not on P-256: refused (it is also too long for P-256)
        assertFalse(CatalogueVerifier.verify(catalogueBytes, sig, pair.public))
        assertTrue(CatalogueVerifier.verify(catalogueBytes, signature, CatalogueVerifier.parsePublicKey(pem)))
    }

    @Test fun committedCatalogueParses() {
        val c = Catalogue.parse(String(catalogueBytes, Charsets.UTF_8))
        assertEquals(76, c.patterns.size)
        assertEquals(setOf("gms", "alarm", "shealth", "shealth-cn"), c.profiles.keys)
    }

    @Test fun chinaFromIsParsedOnSamsungHealth() {
        val c = Catalogue.parse(String(catalogueBytes, Charsets.UTF_8))
        val out = c.outputs.first { it.id == "shealth-phone" }
        assertEquals(OutputSource.Patched("shealth-phone-cn", "shealth-cn"), out.chinaFrom)
        assertEquals(out.from, out.sourceFor(false))
        assertEquals(out.chinaFrom, out.sourceFor(true))
        assertEquals(1, c.outputs.count { it.chinaFrom != null })
        val bridge = c.outputs.first { it.from is OutputSource.OwnApp }
        assertEquals("no chinaFrom: the one source in either mode", bridge.from, bridge.sourceFor(true))
    }

    private val chinaFromJson = "\"input\": \"shealth-phone-cn\",\n        \"profile\": \"shealth-cn\""

    private fun assertChinaFromRejected(replacement: String, needle: String) {
        val text = mutated { it.replace(chinaFromJson, replacement) }
        assertTrue("the mutation did not apply", text != String(catalogueBytes, Charsets.UTF_8))
        try {
            Catalogue.parse(text)
            fail("accepted: $replacement")
        } catch (e: CatalogueException) {
            assertTrue(e.problems.toString(), e.problems.any { needle in it })
        }
    }

    @Test fun chinaFromIsValidated() {
        assertChinaFromRejected("\"input\": \"nope\", \"profile\": \"shealth-cn\"", "chinaFrom.input 'nope' is not in inputs")
        assertChinaFromRejected("\"input\": \"shm-phone\", \"profile\": \"shealth-cn\"", "has another package than")
        assertChinaFromRejected("\"input\": \"shm-watch\", \"profile\": \"shealth-cn\"", "targets 'watch'")
        assertChinaFromRejected("\"input\": \"shealth-phone-cn\", \"profile\": \"nope\"", "chinaFrom.profile 'nope' is not in profiles")
        assertChinaFromRejected("\"input\": \"shealth-phone-cn\", \"profile\": \"gms\"", "has no patterns for the family")
        assertChinaFromRejected("\"input\": \"shealth-phone\", \"profile\": \"shealth-cn\"", "chinaFrom.input must differ from from.input")
        assertChinaFromRejected("\"input\": \"shealth-phone-cn\"", "chinaFrom must be")
    }

    @Test fun chinaFromIsRefusedOnAnOwnApp() {
        val text = mutated {
            it.replaceFirst(Regex("(\"from\": \\{\\s*\"ownApp\": \"[^\"]+\"\\s*\\})"), "$1, \"chinaFrom\": {\"input\": \"shealth-phone-cn\", \"profile\": \"shealth-cn\"}")
        }
        assertTrue("the mutation did not apply", text != String(catalogueBytes, Charsets.UTF_8))
        try {
            Catalogue.parse(text)
            fail()
        } catch (e: CatalogueException) {
            assertTrue(e.problems.toString(), e.problems.any { "chinaFrom is only allowed on an output built from an input" in it })
        }
    }

    private fun mutated(edit: (String) -> String) =
        edit(String(catalogueBytes, Charsets.UTF_8))

    @Test fun unknownOpIsRejected() {
        val text = mutated { it.replaceFirst("\"op\": \"manifestExpect\"", "\"op\": \"noSuchOp\"") }
        try {
            Catalogue.parse(text)
            fail()
        } catch (e: CatalogueException) {
            assertTrue(e.problems.any { "unknown op 'noSuchOp'" in it })
        }
    }

    @Test fun secureSettingValueMayNotStartWithDash() {
        val text = mutated {
            it.replaceFirst(
                "\"kind\": \"appop\",\n        \"op\": \"SCHEDULE_EXACT_ALARM\",\n        \"mode\": \"allow\"",
                "\"kind\": \"secureSetting\",\n        \"key\": \"some_setting\",\n        \"value\": \"--user\"",
            )
        }
        assertTrue(text != String(catalogueBytes, Charsets.UTF_8))
        try {
            Catalogue.parse(text)
            fail()
        } catch (e: CatalogueException) {
            assertTrue(e.problems.any { "field 'value'" in it })
        }
    }

    private fun withFirstAppopAs(grantJson: String): String = mutated {
        it.replaceFirst(
            "\"kind\": \"appop\",\n        \"op\": \"SCHEDULE_EXACT_ALARM\",\n        \"mode\": \"allow\"",
            grantJson,
        )
    }

    @Test fun globalSettingGrantIsAccepted() {
        val text = withFirstAppopAs(
            "\"kind\": \"globalSetting\",\n        \"key\": \"some_list_key\",\n        \"value\": \"Lcom/example/other/\"",
        )
        assertTrue(text != String(catalogueBytes, Charsets.UTF_8))
        val c = Catalogue.parse(text)
        val grant = c.grants.getValue("shm-watch").single { it.fields["key"] == "some_list_key" }
        assertEquals("globalSetting", grant.kind)
        assertEquals("Lcom/example/other/", grant.fields.getValue("value"))
        assertFalse(grant.optional)
        // The committed entry for the watch sensor-manager exemption parses too.
        val watch = c.grants.getValue("shm-watch").single { it.fields["key"] == "hidden_api_blacklist_exemptions" }
        assertEquals("Lcom/samsung/android/hardware/sensormanager/", watch.fields.getValue("value"))
    }

    @Test fun globalSettingGrantRejectsUnsafeValues() {
        for ((grantJson, field) in listOf(
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"Lcom/foo bar/\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"Lcom/foo/;id\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"Lcom/foo/'\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"com/samsung/android/hardware/sensormanager/\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"L${"a".repeat(128)}\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"Bad Key\",\n        \"value\": \"Lcom/foo/\"" to "key",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\"" to "value",
            "\"kind\": \"globalSetting\",\n        \"key\": \"hidden_api_blacklist_exemptions\",\n        \"value\": \"Lcom/foo/\",\n        \"extra\": \"x\"" to "unknown fields",
        )) {
            val text = withFirstAppopAs(grantJson)
            assertTrue(text != String(catalogueBytes, Charsets.UTF_8))
            try {
                Catalogue.parse(text)
                fail(grantJson)
            } catch (e: CatalogueException) {
                assertTrue(e.problems.toString(), e.problems.any { field in it })
            }
        }
    }

    @Test fun malformedInputsAreCatalogueErrors() {
        for (bad in listOf("5", "{}", "{\"id\": \"x\"}")) {
            val text = mutated { it.replaceFirst("\"inputs\": [", "\"inputs\": [$bad, ") }
            try {
                Catalogue.parse(text)
                fail(bad)
            } catch (e: CatalogueException) {
                assertTrue(e.problems.toString(), e.problems.any { "inputs[0]" in it })
            }
        }
        val dupSha = mutated { it.replaceFirst(Regex("\"sha256\": \"[0-9a-f]{64}\""), "\"sha256\": \"ABC\"") }
        try {
            Catalogue.parse(dupSha)
            fail()
        } catch (e: CatalogueException) {
            assertTrue(e.problems.any { "sha256" in it })
        }
    }

    @Test fun committedCatalogueOptionalPatterns() {
        val c = Catalogue.parse(String(catalogueBytes, Charsets.UTF_8))
        assertEquals(
            setOf(
                "shm-min-age-22-to-16", "watch-min-age-22-to-16", "shm-setup-network-gate", "shm-sleep-apnea-support", "shm-sleep-countries", "watch-apnea-country",
                "watch-apnea-reeval-not-supported", "alarm-force-sound-vibrate", "alarm-hide-launcher", "alarm-relabel",
                "shealth-oobe-local", "shealth-china-account-gate", "shealth-capability-gates", "shealth-capability-gates-v72", "shealth-fitness-cn-sim", "shealth-launcher-badge",
                "shm-launcher-badge", "shm-samsung-health-link-off", "shm-health-connect-bp-sync",
            ),
            c.patterns.values.filter { it.optional }.map { it.id }.toSet(),
        )
        assertEquals(
            setOf("shm-sleep-apnea-support", "shm-sleep-countries", "watch-apnea-country", "watch-apnea-reeval-not-supported"),
            c.patterns.values.filter { it.optionGroup == "sleep-apnea" }.map { it.id }.toSet(),
        )
        assertEquals(
            setOf("shm-min-age-22-to-16", "watch-min-age-22-to-16"),
            c.patterns.values.filter { it.optionGroup == "minimum-age" }.map { it.id }.toSet(),
        )
        assertEquals(
            setOf("shealth-oobe-local", "shealth-china-account-gate"),
            c.patterns.values.filter { it.offByDefault }.map { it.id }.toSet(),
        )
        c.requireDisablable(c.patterns.values.filter { it.optional }.map { it.id }.toSet())
    }

    @Test fun offByDefaultFieldIsTypeChecked() {
        val anchor = "\"offByDefault\": true"
        assertTrue(mutated { it }.contains(anchor))
        for ((bad, expected) in listOf(
            "\"offByDefault\": 5" to "offByDefault must be a boolean",
        )) {
            val mutatedText = mutated { it.replaceFirst(anchor, bad) }
            try {
                Catalogue.parse(mutatedText)
                fail(bad)
            } catch (e: CatalogueException) {
                assertTrue(e.problems.toString(), e.problems.any { expected in it })
            }
        }
        // offByDefault without optional: rewrite the shealth-oobe-local pattern's optional flag
        val both = "\"optional\": true,\n      \"offByDefault\": true"
        val noOptional = mutated { it.replaceFirst(both, "\"optional\": false,\n      \"offByDefault\": true") }
        try {
            Catalogue.parse(noOptional)
            fail(noOptional)
        } catch (e: CatalogueException) {
            assertTrue(e.problems.toString(), e.problems.any { "offByDefault is only allowed on optional" in it })
        }
    }

    @Test fun optionGroupFieldIsTypeChecked() {
        val anchor = "\"optionGroup\": \"sleep-apnea\""
        assertTrue(mutated { it }.contains(anchor))
        for ((bad, expected) in listOf(
            "\"optionGroup\": 5" to "kebab-case",
            "\"optionGroup\": \"Sleep Apnea\"" to "kebab-case",
            "\"optionGroup\": \"lonely\"" to "at least two",
        )) {
            // only the first member changes, so for "lonely" the group of the other two stays valid
            val mutatedText = mutated { it.replaceFirst(anchor, bad) }
            try {
                Catalogue.parse(mutatedText)
                fail(bad)
            } catch (e: CatalogueException) {
                assertTrue(e.problems.toString(), e.problems.any { expected in it })
            }
        }
    }

    @Test fun parseSignedVerifiesBeforeParsing() {
        val key = CatalogueVerifier.parsePublicKey(pem)
        assertEquals(76, Catalogue.parseSigned(catalogueBytes, signature, key).patterns.size)
        val tampered = catalogueBytes.copyOf().also { it[100] = (it[100].toInt() xor 1).toByte() }
        try {
            Catalogue.parseSigned(tampered, signature, key)
            fail()
        } catch (e: CatalogueException) {
            assertTrue(e.problems.any { "signature" in it })
        }
    }

    @Test fun duplicateKeysAreRejected() {
        try {
            Catalogue.parse("{\"schema\": 2, \"schema\": 2}")
            fail()
        } catch (e: CatalogueException) {
            // expected
        }
    }

    /** The stored-account-type step must still match its own patched form: the post-build
     *  self-check re-runs the pattern on the recompiled APK (issue #19 build failure). */
    @Test fun samsungAccountTypeStepVerifiesAfterApply() {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(String(catalogueBytes)) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val ops = (patterns["shealth-samsung-account-absent"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>
        val step = ops.single { it["op"] == "insertInMethodAtMatch" }
        val path = "smali/com/samsung/android/service/health/server/account/SHealthAccountManager.smali"
        val f = Fixture()
        f.smali.put(path, ACCOUNT_MANAGER_SMALI)
        val op = OpRegistry.prepare("insertInMethodAtMatch", step - "op")
        assertEquals(1, op.apply(f.ctx).size)
        val patched = f.smali.get(path)!!
        assertTrue("move-result v2\n\n    const/4 v2, 0x0\n\n    if-eqz v2, :cond_5" in patched)
        assertFalse("move-result v7\n\n    const/4 v7, 0x0" in patched)
        assertEquals(1, op.verifyApplied(f.ctx).size)
        // the on-device self-check reads the rebuilt APK, where every label is `:L`
        val rebuilt = PatchContext(CanonicalLabelsTree(f.smali), { error("no manifest") }, { error("no resources") }, canon = SmaliText::canonLabels)
        assertEquals(1, op.verifyApplied(rebuilt).size)
        op.apply(f.ctx)
        assertEquals(patched, f.smali.get(path))
    }

    /** The Knox step reports an unsupported Knox version, so Samsung phones take the Android key
     *  store path, and it must still match its own patched form for the self-check (issue #19). */
    @Test fun knoxVersionStepAppliesAndVerifies() {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(String(catalogueBytes)) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val step = ((patterns["shealth-knox-absent"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>).single()
        val path = "smali_classes6/com/samsung/android/service/health/security/KnoxAdapter.smali"
        val f = Fixture()
        f.smali.put(path, KNOX_ADAPTER_SMALI)
        val op = OpRegistry.prepare(step["op"] as String, step - "op")
        assertEquals(1, op.apply(f.ctx).size)
        val patched = f.smali.get(path)!!
        assertFalse("EnterpriseDeviceManager;->getAPILevel" in patched)
        assertTrue("isSupportedKnoxVersion()Z\n    .locals 1\n\n    const/4 v0, 0x0\n\n    return v0\n.end method" in patched)
        assertTrue("isSupportedTimaVersion()Z\n    .locals 1" in patched)
        assertEquals(1, op.verifyApplied(f.ctx).size)
        op.apply(f.ctx)
        assertEquals(patched, f.smali.get(path))
    }

    /** Local-only mode also answers the first-run wizard's two sign-in checks with false, so
     *  neither the welcome screen nor the onResume of a wizard screen opens the Samsung Account
     *  sign-in screen (issue #32). Only the two checks are replaced, the other HomeOobeUtil methods
     *  stay, and both verify after apply. The synchronous check is found by its shape, so it is
     *  found in 7.2.0.041 (direct isDeviceSignInSamsungAccount call) and in 7.2.0.045 (the call
     *  moved to a shared R8 helper), and its `()Z` twin l, which uses if-eqz, is left alone.
     *  Applying them again is not covered: the body anchors are gone once applied, as for the
     *  state getter op. */
    @Test fun oobeLocalWizardChecksApplyAndVerify() {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(String(catalogueBytes)) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val ops = (patterns["shealth-oobe-local"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>
        assertEquals(5, ops.size)
        assertTrue(OOBE_M_041 in OOBE_UTIL_SMALI)
        for (smali in listOf(OOBE_UTIL_SMALI, OOBE_UTIL_SMALI.replace(OOBE_M_041, OOBE_M_045))) {
            val path = "smali/t4g.smali"
            val f = Fixture()
            f.smali.put(path, smali)
            val prepared = ops.subList(1, 3).map { OpRegistry.prepare(it["op"] as String, it - "op") }
            for (op in prepared) assertEquals(1, op.apply(f.ctx).size)
            val patched = f.smali.get(path)!!
            assertFalse("Lcom/samsung/android/sdk/healthdata/privileged/samsungaccount/SamsungAccountUtils;->isDeviceSignInSamsungAccount" in patched)
            assertFalse("Ld4v;->w" in patched)
            assertTrue("n(Landroid/app/Activity;Lv06;)Ljava/lang/Object;\n    .locals 0\n\n" +
                "    sget-object p0, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;\n\n    return-object p0\n.end method" in patched)
            assertTrue("m()Z\n    .locals 1\n\n    const/4 v0, 0x0\n\n    return v0\n.end method" in patched)
            assertTrue("b(Landroid/app/Activity;Lv06;)Ljava/lang/Object;\n    .locals 1" in patched)
            assertTrue("l()Z\n    .locals 1\n\n    invoke-static {}, Ls990;->T()Z" in patched)
            assertTrue("    invoke-static {v0}, Lec5;->C(Ljava/lang/String;)Z" in patched)
            for (op in prepared) assertEquals(1, op.verifyApplied(f.ctx).size)
        }
    }

    /** Local-only mode makes every Korean old-child account check result report that the account
     *  info was read with no error, so the wizard goes on to the consents instead of closing with
     *  a server error when there is no Samsung Account (issue #32). The Korean-child flag is kept,
     *  and the other constructor is not touched. Applying it again changes nothing. */
    @Test fun oobeLocalKcbResultAppliesAndIsIdempotent() {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(String(catalogueBytes)) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val step = ((patterns["shealth-oobe-local"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>)[3]
        val path = "smali_classes4/bqi.smali"
        val f = Fixture()
        f.smali.put(path, KCB_RESULT_SMALI)
        val op = OpRegistry.prepare(step["op"] as String, step - "op")
        assertEquals(1, op.apply(f.ctx).size)
        val patched = f.smali.get(path)!!
        assertTrue("    .line 3\n    const/4 p1, 0x0\n\n    const/4 p2, 0x1\n\n    iput-boolean p2, p0, Lbqi;->a:Z\n" in patched)
        assertTrue("    iput-boolean p3, p0, Lbqi;->c:Z" in patched)
        assertEquals(1, Regex("const/4 p2, 0x1").findAll(patched).count())
        assertTrue("<init>(IIZ)V\n    .locals 0\n\n    and-int/lit8 p2, p2, 0x2" in patched)
        assertEquals(1, op.verifyApplied(f.ctx).size)
        val rebuilt = PatchContext(CanonicalLabelsTree(f.smali), { error("no manifest") }, { error("no resources") }, canon = SmaliText::canonLabels)
        assertEquals(1, op.verifyApplied(rebuilt).size)
        op.apply(f.ctx)
        assertEquals(patched, f.smali.get(path))
    }

    /** Local-only mode makes the wizard's consent step take its "already initialized" branch, so
     *  it goes on to the next step instead of stopping on a spinner: with no Samsung Account the
     *  consent sync from the server returns without a result (issue #32). The rest of the method
     *  is kept, and applying it again changes nothing. */
    @Test fun oobeLocalConsentStepAppliesAndIsIdempotent() {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(String(catalogueBytes)) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val step = ((patterns["shealth-oobe-local"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>)[4]
        val path = "smali/d9p.smali"
        val f = Fixture()
        f.smali.put(path, CONSENT_INIT_SMALI)
        val op = OpRegistry.prepare(step["op"] as String, step - "op")
        assertEquals(1, op.apply(f.ctx).size)
        val patched = f.smali.get(path)!!
        assertTrue("    move-result v0\n\n    const/4 v0, 0x1\n\n    if-eqz v0, :cond_0\n\n" +
            "    const-string v0, \"Cms Already initialized\"" in patched)
        assertTrue("    const-string p1, \"Check Cms Flow\"" in patched)
        assertEquals(1, op.verifyApplied(f.ctx).size)
        // the on-device self-check reads the rebuilt APK, where every label is `:L`
        val rebuilt = PatchContext(CanonicalLabelsTree(f.smali), { error("no manifest") }, { error("no resources") }, canon = SmaliText::canonLabels)
        assertEquals(1, op.verifyApplied(rebuilt).size)
        op.apply(f.ctx)
        assertEquals(patched, f.smali.get(path))
    }

    private companion object {
        /** HomeOobeUtil in 7.2.0.041, cut down: the two sign-in checks (n and m) and two methods
         *  with the same signatures (b and l) that must not be touched; l names "getContext(...)"
         *  too, as in the APK. */
        val OOBE_UTIL_SMALI = """
            .class public final Lt4g;
            .super Ljava/lang/Object;

            .method public final b(Landroid/app/Activity;Lv06;)Ljava/lang/Object;
                .locals 1

                const-string v0, "SHEALTH#HomeOobeUtil"

                sget-object v0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;

                return-object v0
            .end method

            .method public final n(Landroid/app/Activity;Lv06;)Ljava/lang/Object;
                .locals 3

                const-string v1, "SHEALTH#HomeOobeUtil"

                const-string v2, "Exception occured from SamsungAccountUtils.isDeviceSignInSamsungAccountAsync: "

                invoke-static {v1, v2}, Lcom/samsung/android/app/shealth/util/LOG;->i(Ljava/lang/String;Ljava/lang/String;)V

                sget-object v0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;

                return-object v0
            .end method

            .method public static l()Z
                .locals 1

                invoke-static {}, Ls990;->T()Z

                move-result v0

                if-eqz v0, :cond_0

                const-string v0, "getContext(...)"

                invoke-static {v0}, Lec5;->C(Ljava/lang/String;)Z

                move-result v0

                if-eqz v0, :cond_0

                const/4 v0, 0x1

                return v0

                :cond_0
                const/4 v0, 0x0

                return v0
            .end method

            .method public static m()Z
                .locals 2

                invoke-static {}, Ls990;->R()Z

                move-result v0

                if-nez v0, :cond_0

                invoke-static {}, Lcom/samsung/android/app/shealth/app/helper/ContextHolder;->getContext()Landroid/content/Context;

                move-result-object v0

                const-string v1, "getContext(...)"

                invoke-static {v0, v1}, Li9i;->m(Ljava/lang/Object;Ljava/lang/String;)V

                invoke-static {v0}, Lcom/samsung/android/sdk/healthdata/privileged/samsungaccount/SamsungAccountUtils;->isDeviceSignInSamsungAccount(Landroid/content/Context;)Z

                move-result v0

                if-nez v0, :cond_0

                const/4 v0, 0x1

                return v0

                :cond_0
                const/4 v0, 0x0

                return v0
            .end method
        """.trimIndent() + "\n"

        /** The body of the synchronous sign-in check m in 7.2.0.041 (as in [OOBE_UTIL_SMALI]) ... */
        val OOBE_M_041 = """
                invoke-static {}, Lcom/samsung/android/app/shealth/app/helper/ContextHolder;->getContext()Landroid/content/Context;

                move-result-object v0

                const-string v1, "getContext(...)"

                invoke-static {v0, v1}, Li9i;->m(Ljava/lang/Object;Ljava/lang/String;)V

                invoke-static {v0}, Lcom/samsung/android/sdk/healthdata/privileged/samsungaccount/SamsungAccountUtils;->isDeviceSignInSamsungAccount(Landroid/content/Context;)Z
        """.trimIndent().lines().joinToString("\n") { if (it.isEmpty()) it else "    $it" }

        /** ... and in 7.2.0.045, where R8 moved the context lookup and the sign-in call into a
         *  shared helper that takes the null-check message. */
        val OOBE_M_045 = """
                const-string v0, "getContext(...)"

                invoke-static {v0}, Ld4v;->w(Ljava/lang/String;)Z
        """.trimIndent().lines().joinToString("\n") { if (it.isEmpty()) it else "    $it" }

        /** KcbOldChildResult in 7.2.0.041, cut down: both constructors and toString. */
        val KCB_RESULT_SMALI = """
            .class public final Lbqi;
            .super Ljava/lang/Object;

            .field public final a:Z

            .field public final b:I

            .field public final c:Z

            .method public synthetic constructor <init>(IIZ)V
                .locals 0

                and-int/lit8 p2, p2, 0x2

                if-eqz p2, :cond_0

                const/4 p1, -0x1

                :cond_0
                const/4 p2, 0x0

                invoke-direct {p0, p1, p3, p2}, Lbqi;-><init>(IZZ)V

                return-void
            .end method

            .method public constructor <init>(IZZ)V
                .locals 0

                .line 2
                invoke-direct {p0}, Ljava/lang/Object;-><init>()V

                .line 3
                iput-boolean p2, p0, Lbqi;->a:Z

                .line 4
                iput p1, p0, Lbqi;->b:I

                .line 5
                iput-boolean p3, p0, Lbqi;->c:Z

                return-void
            .end method

            .method public final toString()Ljava/lang/String;
                .locals 1

                const-string v0, "KcbOldChildResult(isCheckingSaInfoSuccess="

                return-object v0
            .end method
        """.trimIndent() + "\n"

        /** OobeConsentInitHandler in 7.2.0.041, cut down to its handle method. */
        val CONSENT_INIT_SMALI = """
            .class public final Ld9p;
            .super Li9p;

            .method public final b(Lj9p;)V
                .locals 3

                const-string v1, "SHEALTH#OobeConsentInitHandler"

                iget-object v0, p0, Li9p;->d:Ljava/util/LinkedHashMap;

                invoke-virtual {v0, v1}, Ljava/util/LinkedHashMap;->get(Ljava/lang/Object;)Ljava/lang/Object;

                move-result-object v0

                sget-object v2, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;

                invoke-static {v0, v2}, Li9i;->h(Ljava/lang/Object;Ljava/lang/Object;)Z

                move-result v0

                if-eqz v0, :cond_0

                const-string v0, "Cms Already initialized"

                invoke-static {v1, v0}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

                return-void

                :cond_0
                const-string p1, "Check Cms Flow"

                invoke-static {v1, p1}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I

                return-void
            .end method
        """.trimIndent() + "\n"

        val KNOX_ADAPTER_SMALI = """
            .class public abstract Lcom/samsung/android/service/health/security/KnoxAdapter;
            .super Ljava/lang/Object;

            .method private static isSupportedKnoxVersion()Z
                .locals 2

                sget-boolean v0, Lcom/samsung/android/service/health/security/KnoxAdapter;->sIsKnoxSupported:Z

                if-nez v0, :cond_1

                :try_start_0
                invoke-static {}, Lcom/samsung/android/knox/EnterpriseDeviceManager;->getAPILevel()I

                move-result v0

                const/16 v1, 0x14

                if-lt v0, v1, :cond_0

                const/4 v0, 0x1

                goto :goto_0

                :cond_0
                const/4 v0, 0x0

                :goto_0
                sput-boolean v0, Lcom/samsung/android/service/health/security/KnoxAdapter;->sIsKnoxSupported:Z
                :try_end_0
                .catch Ljava/lang/RuntimeException; {:try_start_0 .. :try_end_0} :catch_0

                :catch_0
                :cond_1
                sget-boolean v0, Lcom/samsung/android/service/health/security/KnoxAdapter;->sIsKnoxSupported:Z

                return v0
            .end method

            .method public static isSupportedTimaVersion()Z
                .locals 1

                const/4 v0, 0x1

                return v0
            .end method
        """.trimIndent() + "\n"


        val ACCOUNT_MANAGER_SMALI = """
            .class public Lcom/samsung/android/service/health/server/account/SHealthAccountManager;
            .super Ljava/lang/Object;

            .method public static initializeHealthAccount(Landroid/content/Context;)V
                .locals 9

                const-string v7, "com.osp.app.signin"

                invoke-virtual {v7, v6}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

                move-result v7

                if-eqz v7, :cond_0

                if-eqz v5, :cond_1

                :cond_4
                const-string v2, "com.osp.app.signin"

                invoke-virtual {v2, v6}, Ljava/lang/String;->equals(Ljava/lang/Object;)Z

                move-result v2

                if-eqz v2, :cond_5

                invoke-static {v6}, Lcom/samsung/android/service/health/server/account/AccountType;->getAccountType(Ljava/lang/String;)Lcom/samsung/android/service/health/server/account/AccountType;

                :cond_5
                return-void
            .end method
        """.trimIndent() + "\n"
    }
}
