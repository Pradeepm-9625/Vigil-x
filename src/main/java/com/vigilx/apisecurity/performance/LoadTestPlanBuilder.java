package com.vigilx.apisecurity.performance;

import java.util.List;

import com.vigilx.apisecurity.inventory.ApiDefinition;
import com.vigilx.apisecurity.performance.CrudLifecycleGrouper.CrudGroup;
import com.vigilx.apisecurity.performance.CrudLifecycleGrouper.GroupingResult;

/**
 * Generates the "load test" JMeter plan: the same proven structure {@link JmeterPlanBuilder} already
 * uses (one Thread Group, one Header Manager carrying the token obtained once, a Constant Timer, one
 * HTTP Request sampler per API, a Simple Data Writer) plus one addition that class deliberately does
 * not have - an expected-status check under every sampler, enforcing the live response code against
 * the status this exact API was actually observed returning in the real capture
 * ({@link ApiDefinition#sampleStatus()}). That is the "expected result" a load-test PASS/FAIL is
 * judged against - never invented, never a blanket "any 2xx". See
 * {@link #appendResponseAssertion(StringBuilder, ApiDefinition)} for why that check is a JSR223
 * PostProcessor and not a plain JMeter Response Assertion.
 *
 * <p>A separate class rather than a change to {@link JmeterPlanBuilder}: that class is already relied
 * on by {@code JmeterPerformanceTest}, and its own javadoc is explicit that it "never filters" and
 * emits exactly what it is given - adding an assertion there would change its output for every
 * existing caller. This class is additive only.
 */
public final class LoadTestPlanBuilder {

    private LoadTestPlanBuilder() {
    }

    public static String build(String testPlanName, String host, int port, String bearerToken,
                               List<ApiDefinition> getApis, LoadProfile profile) {
        StringBuilder xml = new StringBuilder();
        appendPlanOpen(xml, testPlanName, bearerToken, new String[0][]);

        appendThreadGroup(xml, testPlanName, profile);
        xml.append("      <hashTree>\n");

        appendHttpDefaults(xml, host, port);
        xml.append("        <hashTree/>\n");

        appendHeaderManager(xml);
        xml.append("        <hashTree/>\n");

        appendConstantTimer(xml, profile.thinkTimeMs());
        xml.append("        <hashTree/>\n");

        // Real CREATE -> UPDATE lifecycles first, discovered purely from the inventory's own
        // POST-base / PUT-PATCH-{id} shape - never a hard-coded resource list. Placed ahead of every
        // standalone sampler so a dependent write never has a chance to run before the data it needs
        // exists (this thread group has exactly one flat sampler sequence per iteration, executed top
        // to bottom). DELETE for every one of these resources is deliberately NOT emitted here - see
        // the end-of-iteration block below.
        GroupingResult grouping = CrudLifecycleGrouper.group(getApis);
        for (CrudGroup group : grouping.groups()) {
            appendCrudCreateAndUpdate(xml, group);
        }

        // A captured login call (POST .../login) runs before every other standalone sampler, never
        // wherever it happened to land in the raw captured order - its JSON Extractor (below) must
        // execute before anything that depends on ${accessToken}, and JMeter runs one thread's
        // samplers top-to-bottom within an iteration. Every other standalone sampler keeps its
        // original relative order (a stable partition, not a full re-sort).
        List<ApiDefinition> orderedStandalone = new java.util.ArrayList<>();
        for (ApiDefinition definition : grouping.standalone()) {
            if (isLoginApi(definition)) {
                orderedStandalone.add(definition);
            }
        }
        for (ApiDefinition definition : grouping.standalone()) {
            if (!isLoginApi(definition)) {
                orderedStandalone.add(definition);
            }
        }

        for (ApiDefinition definition : orderedStandalone) {
            appendHttpSampler(xml, definition, null);
            // The sampler's own hashTree now carries its Response Assertion as a child - the
            // assertion travels with (and only applies to) this one sampler, exactly like the JMeter
            // GUI itself nests it, never a sibling that could be mistaken for applying test-plan-wide.
            xml.append("        <hashTree>\n");
            // appendResponseAssertion() writes nothing when this definition has no real captured
            // status (sampleStatus() <= 0) - the paired closing hashTree below must only be emitted
            // when an element actually precedes it, otherwise this sampler's hashTree starts with an
            // orphan <hashTree/> with no element to pair it to, which corrupts the plan (confirmed
            // live: JMeter's own XStream loader then throws "HeaderManager cannot be cast to
            // HashTree" trying to parse it - the same duplicate/orphan-hashTree bug class the
            // isLoginApi() comment below already describes fixing once).
            if (appendResponseAssertion(xml, definition)) {
                xml.append("          <hashTree/>\n");
            }
            if (isLoginApi(definition)) {
                // Overwrites the seeded ${accessToken} (see TestPlan.user_defined_variables above)
                // with the real token this exact login response returned - $.accessToken is the
                // same field ApiAuthClient.login() already parses, never a guessed field name.
                // appendJsonExtractor() emits its own trailing hashTree, so nothing else is added
                // after it - an extra one here was found live to corrupt the plan (the same
                // duplicate-hashTree class of bug appendCrudLifecycle() already had and was fixed).
                appendJsonExtractor(xml, "accessToken", "$.accessToken");
            }
            xml.append("        </hashTree>\n");
        }

        // Every DELETE runs LAST, after every standalone sampler and every other lifecycle's
        // CREATE/UPDATE - the true end of this thread's one iteration ("end session"), never
        // interleaved between lifecycles the way CREATE->UPDATE->DELETE->CREATE->UPDATE->DELETE... was
        // before. A standalone sampler (e.g. a plain GET/PUT the grouper could not tie to a captured
        // POST, so it still carries its own original, now-stale literal id) was found live to 404
        // precisely because an EARLIER lifecycle's DELETE had already run and removed the one real
        // resource that iteration created - deleting everything only once nothing in this iteration can
        // still reference it removes that ordering hazard entirely.
        for (CrudGroup group : grouping.groups()) {
            appendCrudDelete(xml, group);
        }

        xml.append("      </hashTree>\n");
        xml.append("    </hashTree>\n");

        appendResultCollector(xml);
        xml.append("    <hashTree/>\n");

        xml.append("  </hashTree>\n");
        xml.append("</jmeterTestPlan>\n");
        return xml.toString();
    }

    /**
     * XML prologue through the open TestPlan children hashTree, shared by {@link #build} and
     * {@link #buildOrdered}. ${accessToken} is seeded with whatever token was available at generation
     * time (real for a plan built via ApiAuthClient.login(), empty otherwise) - never left undefined,
     * so it always resolves from the very first sampler; a login sampler's own JSON Extractor then
     * overwrites it with the real, freshly-observed token. {@code extraVariables} are additional
     * {name, value} User Defined Variables.
     */
    private static void appendPlanOpen(StringBuilder xml, String testPlanName, String bearerToken,
                                       String[][] extraVariables) {
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<jmeterTestPlan version=\"1.2\" properties=\"5.0\" jmeter=\"5.6.3\">\n");
        xml.append("  <hashTree>\n");
        xml.append("    <TestPlan guiclass=\"TestPlanGui\" testclass=\"TestPlan\" testname=\"")
                .append(escape(testPlanName)).append("\" enabled=\"true\">\n");
        xml.append("      <boolProp name=\"TestPlan.functional_mode\">false</boolProp>\n");
        xml.append("      <boolProp name=\"TestPlan.tearDown_on_shutdown\">true</boolProp>\n");
        xml.append("      <boolProp name=\"TestPlan.serialize_threadgroups\">false</boolProp>\n");
        xml.append("      <elementProp name=\"TestPlan.user_defined_variables\" elementType=\"Arguments\" "
                + "guiclass=\"ArgumentsPanel\" testclass=\"Arguments\" testname=\"User Defined Variables\" "
                + "enabled=\"true\">\n");
        xml.append("        <collectionProp name=\"Arguments.arguments\">\n");
        appendVariable(xml, "accessToken", bearerToken);
        for (String[] variable : extraVariables) {
            appendVariable(xml, variable[0], variable[1]);
        }
        xml.append("        </collectionProp>\n");
        xml.append("      </elementProp>\n");
        xml.append("    </TestPlan>\n");
        xml.append("    <hashTree>\n");
    }

    private static void appendVariable(StringBuilder xml, String name, String value) {
        xml.append("          <elementProp name=\"").append(escape(name)).append("\" elementType=\"Argument\">\n");
        xml.append("            <stringProp name=\"Argument.name\">").append(escape(name)).append("</stringProp>\n");
        xml.append("            <stringProp name=\"Argument.value\">").append(escape(value == null ? "" : value))
                .append("</stringProp>\n");
        xml.append("            <stringProp name=\"Argument.metadata\">=</stringProp>\n");
        xml.append("          </elementProp>\n");
    }

    /**
     * Order-preserving plan for a soak run: exactly one HTTP sampler per captured request occurrence,
     * in captured order, duplicates kept - NO CRUD grouping, NO login reordering, NO deduplication
     * (every one of those would change what/where the JMX replays). Each sampler carries its own
     * captured scheme/host/port, path+query, body and (non-transport) headers, so a plan spanning
     * several hosts/ports still replays each call against the host it was really made to.
     *
     * @param requests same-index-aligned with {@code definitions}; {@code definitions.get(i)} is
     *                 the {@link ApiDefinition} view of {@code requests.get(i)} (status/body/path)
     */
    public static String buildOrdered(String testPlanName, String defaultHost, int defaultPort,
                                      String bearerToken, List<ApiDefinition> definitions,
                                      List<java.util.Map<String, String>> extraHeaders,
                                      List<String> schemes, String loginEmail, String loginPassword,
                                      String devicePassword, LoadProfile profile) {
        return buildOrdered(testPlanName, defaultHost, defaultPort, bearerToken, definitions, extraHeaders,
                schemes, loginEmail, loginPassword, devicePassword, profile, null, null);
    }

    /**
     * As above, plus:
     *
     * @param createdIds     same-index-aligned with {@code definitions}: the {@code "id"} each captured
     *                       POST really returned (else {@code null}). When known, a captured id is only
     *                       ever chained to the POST that actually created it - and chained everywhere
     *                       it appears afterwards (path, query, body, any method) - instead of being
     *                       guessed from "the latest POST on the same base path" (which pointed reads of
     *                       other, pre-existing records at a just-created/deleted one -> 404).
     * @param uploadFilePath a real file to send for every multipart upload sampler (else the old
     *                       text placeholder, which the server rejects as "Unsupported file type").
     */
    public static String buildOrdered(String testPlanName, String defaultHost, int defaultPort,
                                      String bearerToken, List<ApiDefinition> definitions,
                                      List<java.util.Map<String, String>> extraHeaders,
                                      List<String> schemes, String loginEmail, String loginPassword,
                                      String devicePassword, LoadProfile profile, List<String> createdIds,
                                      String uploadFilePath) {
        StringBuilder xml = new StringBuilder();
        appendPlanOpen(xml, testPlanName, bearerToken, new String[][] {
                {"loginEmail", loginEmail}, {"loginPassword", loginPassword},
                {"devicePassword", devicePassword}});
        appendSinglePassThreadGroup(xml, testPlanName);
        xml.append("      <hashTree>\n");
        appendHttpDefaults(xml, defaultHost, defaultPort);
        xml.append("        <hashTree/>\n");
        appendHeaderManager(xml);
        xml.append("        <hashTree/>\n");
        xml.append("        <CookieManager guiclass=\"CookiePanel\" testclass=\"CookieManager\" "
                + "testname=\"HTTP Cookie Manager\" enabled=\"true\">\n");
        xml.append("          <collectionProp name=\"CookieManager.cookies\"/>\n");
        xml.append("          <boolProp name=\"CookieManager.clearEachIteration\">false</boolProp>\n");
        xml.append("        </CookieManager>\n");
        xml.append("        <hashTree/>\n");
        appendConstantTimer(xml, profile.thinkTimeMs());
        xml.append("        <hashTree/>\n");

        // Created-id chaining: a captured PUT/PATCH/DELETE on <base>/{id} carries the id from the ORIGINAL
        // run, which does not exist when the plan is replayed (hence 404s). For each such request the
        // most recent earlier POST on the same <base> gets a JSON Extractor ($.id -> createdId_N) and
        // the request's id segment becomes ${createdId_N}. The extractor's default is the originally
        // captured id, so if a create fails the request still behaves exactly as it did before.
        int total = definitions.size();
        java.util.Map<String, Integer> lastPost = new java.util.HashMap<>();
        String[] createdVar = new String[total];
        String[] createdDefault = new String[total];
        String[] rewrittenPath = new String[total];
        String[] rewrittenBody = new String[total];
        java.util.Map<String, Integer> knownIds = new java.util.HashMap<>();
        // The id each captured POST really returned (null = unknown -> the base-path heuristic below
        // applies unchanged). A POST whose id IS known is only ever chained to that exact id.
        String[] postId = new String[total];
        if (createdIds != null) {
            for (int j = 0; j < total && j < createdIds.size(); j++) {
                ApiDefinition d = definitions.get(j);
                String id = createdIds.get(j);
                if (id != null && !id.isBlank() && "POST".equals(d.method()) && !isLoginApi(d)) {
                    postId[j] = id;
                }
            }
        }
        java.util.Map<String, Integer> exactOwner = new java.util.HashMap<>();
        for (int j = 0; j < total; j++) {
            ApiDefinition d = definitions.get(j);
            if (j > 0 && postId[j - 1] != null) {
                exactOwner.put(postId[j - 1], j - 1);
            }
            // Parent-id chaining: a body field like "sectionId":"<uuid>" references a record created
            // earlier in the capture (POST .../sections), which does not exist on replay (404). Point it
            // at the id that earlier POST returns; the extractor default keeps the captured id.
            if (d.hasSampleRequestBody() && !"GET".equals(d.method()) && !"DELETE".equals(d.method())) {
                String body = d.sampleRequestBody();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                        "\"([A-Za-z]+)Id\"\\s*:\\s*\"([0-9a-fA-F]{8}-[0-9a-fA-F-]{27})\"").matcher(body);
                StringBuffer out = new StringBuffer();
                boolean changed = false;
                while (m.find()) {
                    String stem = m.group(1).toLowerCase(java.util.Locale.ROOT);
                    int source = -1;
                    for (int k = j - 1; k >= 0 && source < 0; k--) {
                        ApiDefinition c = definitions.get(k);
                        if ("POST".equals(c.method()) && c.normalizedPath() != null
                                && !isLoginApi(c)) {
                            String p = c.normalizedPath().toLowerCase(java.util.Locale.ROOT);
                            String last = p.substring(p.lastIndexOf('/') + 1);
                            if (last.startsWith(stem)) {
                                source = k;
                            }
                        }
                    }
                    // That POST's real created id is known and is a DIFFERENT record: this field
                    // references something pre-existing - keep it (an exact match is chained below).
                    if (source >= 0 && postId[source] != null && !postId[source].equals(m.group(2))) {
                        source = -1;
                    }
                    if (source < 0) {
                        m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(m.group()));
                        continue;
                    }
                    if (createdVar[source] == null) {
                        createdVar[source] = "createdId_" + (source + 1);
                        createdDefault[source] = m.group(2);
                    }
                    m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                            "\"" + m.group(1) + "Id\":\"${" + createdVar[source] + "}\""));
                    changed = true;
                }
                m.appendTail(out);
                if (changed) {
                    rewrittenBody[j] = out.toString();
                }
            }
            if ("POST".equals(d.method())) {
                lastPost.put(d.normalizedPath(), j);
                continue;
            }
            if (!"PUT".equals(d.method()) && !"PATCH".equals(d.method()) && !"DELETE".equals(d.method())
                    && !"GET".equals(d.method())) {
                continue;
            }
            String[] norm = d.normalizedPath().split("/", -1);
            String[] real = d.samplePath().split("/", -1);
            // ApiNormalizer.normalizePath() drops every empty segment, so a trailing "/" never
            // survives into normalizedPath() - but the real captured path genuinely keeps one for
            // several routes this app actually calls with a trailing slash (e.g. "/devices/{id}/",
            // "/users/{id}/"). That left norm.length one short of real.length for every such route,
            // so the very next guard silently skipped id-chaining for ALL of them - confirmed live:
            // every "/devices/{id}/..." sampler kept the literal captured device id instead of the
            // real one this run's own POST /devices created. Strip that one trailing empty element
            // from real (never from norm - it has none to strip) before comparing/rewriting, and put
            // the trailing slash back on the rewritten path afterwards.
            boolean trailingSlash = real.length == norm.length + 1 && real.length > 0
                    && real[real.length - 1].isEmpty();
            if (trailingSlash) {
                real = java.util.Arrays.copyOf(real, real.length - 1);
            }
            if (norm.length != real.length) {
                continue;
            }
            // Every {id} segment (not only the last one, and for GET reads too: 404 "not found" on
            // /devices/{id}/..., /master-configurations/{id}) is pointed at the record created by the
            // most recent earlier POST on that base. The same captured id seen again later maps to
            // the same variable even where no POST base matches (e.g. /recording/status/{id}).
            boolean rewritten = false;
            for (int k = 1; k < norm.length; k++) {
                if (!"{id}".equals(norm[k])) {
                    continue;
                }
                Integer post = lastPost.get(String.join("/", java.util.Arrays.copyOfRange(norm, 0, k)));
                // Same base, but that POST really created a DIFFERENT record: this segment is some
                // other (pre-existing) record, never the just-created one - leave it literal. A
                // segment that IS a known created id is chained by the exact pass below instead.
                if (post != null && postId[post] != null && !postId[post].equals(real[k])) {
                    post = null;
                }
                if (post != null) {
                    if (createdVar[post] == null) {
                        createdVar[post] = "createdId_" + (post + 1);
                        createdDefault[post] = real[k];
                    }
                    knownIds.putIfAbsent(real[k], post);
                }
                Integer source = post != null ? post : knownIds.get(real[k]);
                if (source != null) {
                    real[k] = "${" + createdVar[source] + "}";
                    rewritten = true;
                }
            }
            if (rewritten) {
                rewrittenPath[j] = String.join("/", real) + (trailingSlash ? "/" : "");
            }
        }

        // Exact created-id chaining: every later occurrence of an id a captured POST really returned -
        // in the path (any segment, any method, e.g. POST /devices/{id}/decommission), the query
        // (e.g. ?deviceId=, ?cameraId=) or the body - becomes that POST's ${createdId_N}. Computed
        // before emitting so the creating POST gets its extractor (default = the captured id, so a
        // failed create still replays exactly as before).
        java.util.List<java.util.Map<String, String>> idSubstitutions = new java.util.ArrayList<>();
        for (int i = 0; i < total; i++) {
            ApiDefinition d = definitions.get(i);
            String text = (rewrittenPath[i] != null ? rewrittenPath[i] : String.valueOf(d.samplePath()))
                    + "?" + (d.sampleQuery() == null ? "" : d.sampleQuery())
                    + "\n" + (rewrittenBody[i] != null ? rewrittenBody[i]
                            : (d.sampleRequestBody() == null ? "" : d.sampleRequestBody()));
            java.util.Map<String, String> subs = new java.util.LinkedHashMap<>();
            java.util.Map<String, Integer> latest = new java.util.HashMap<>();
            for (int k = 0; k < i; k++) {
                if (postId[k] != null) {
                    latest.put(postId[k], k);
                }
            }
            for (java.util.Map.Entry<String, Integer> owner : latest.entrySet()) {
                if (!text.contains(owner.getKey())) {
                    continue;
                }
                int k = owner.getValue();
                if (createdVar[k] == null) {
                    createdVar[k] = "createdId_" + (k + 1);
                    createdDefault[k] = postId[k];
                }
                subs.put(owner.getKey(), "${" + createdVar[k] + "}");
            }
            idSubstitutions.add(subs);
        }

        for (int index = 0; index < definitions.size(); index++) {
            ApiDefinition definition = definitions.get(index);
            boolean login = isLoginApi(definition);
            java.util.Map<String, String> headers = extraHeaders.get(index);
            String multipartBody = null;
            String uploadField = null;
            if (headers != null) {
                String contentTypeKey = null;
                for (String key : headers.keySet()) {
                    if ("content-type".equalsIgnoreCase(key)
                            && headers.get(key).toLowerCase(java.util.Locale.ROOT).startsWith("multipart/")) {
                        contentTypeKey = key;
                    }
                }
                if (contentTypeKey != null && uploadFilePath != null) {
                    // A real file is available: send it as a genuine JMeter file upload (the server
                    // rejects the text placeholder below: 400 "Unsupported file type: text/plain").
                    // JMeter writes its own multipart Content-Type + boundary, so the captured one goes.
                    headers = new java.util.LinkedHashMap<>(headers);
                    headers.remove(contentTypeKey);
                    uploadField = multipartFieldName(definition.sampleRequestBody());
                } else if (contentTypeKey != null) {
                    // The captured multipart body is truncated/binary and its boundary can't be replayed
                    // ("Multipart: Unexpected end of form" -> 400): rebuild a complete, valid form.
                    headers = new java.util.LinkedHashMap<>(headers);
                    headers.put(contentTypeKey, "multipart/form-data; boundary=" + MULTIPART_BOUNDARY);
                    multipartBody = buildMultipartBody(definition.sampleRequestBody());
                }
            }
            appendOrderedSampler(xml, index + 1, definition, schemes.get(index), login, rewrittenPath[index],
                    uploadField != null ? null
                            : multipartBody != null ? multipartBody
                            : uniqueNames(definition, rewrittenBody[index] != null
                                    ? rewrittenBody[index] : definition.sampleRequestBody()),
                    idSubstitutions.get(index), uploadField, uploadFilePath);
            xml.append("        <hashTree>\n");
            // A synthetic multipart body (above) is a placeholder, not the real captured upload - its
            // real file bytes/boundary were never capturable (Playwright's own postData() can't return
            // them), so this sampler can never reproduce the real captured outcome. Still replayed
            // (exercises the endpoint for soak purposes), but never asserted on - that would only ever
            // report a false failure, never a real one.
            //
            // appendResponseAssertion() also writes nothing on its own when sampleStatus() <= 0, so
            // either way the paired closing hashTree below must only be emitted when an element was
            // actually written - confirmed live: an unconditional one here left an orphan <hashTree/>
            // with no preceding element on every multipart-body sampler (profile picture / logo
            // uploads), which JMeter's own XStream loader cannot parse ("HeaderManager cannot be cast
            // to HashTree") - this silently produced an unloadable .jmx for any soak run that captured
            // at least one multipart upload.
            if (uploadField != null) {
                // The plan-level HTTP Header Manager sends "Content-Type: application/json" on every
                // sampler, which would replace the multipart/form-data; boundary=... header JMeter
                // generates for this file upload. Drop it for this one sampler only, at runtime.
                xml.append("          <JSR223PreProcessor guiclass=\"TestBeanGUI\" testclass=\"JSR223PreProcessor\" "
                        + "testname=\"Use multipart Content-Type\" enabled=\"true\">\n");
                xml.append("            <stringProp name=\"scriptLanguage\">groovy</stringProp>\n");
                xml.append("            <stringProp name=\"parameters\"></stringProp>\n");
                xml.append("            <stringProp name=\"filename\"></stringProp>\n");
                xml.append("            <stringProp name=\"cacheKey\">true</stringProp>\n");
                xml.append("            <stringProp name=\"script\">").append(escape(
                        "def hm = sampler.getHeaderManager()\n"
                        + "if (hm != null) {\n"
                        + "    for (int i = hm.size() - 1; i >= 0; i--) {\n"
                        + "        if ('Content-Type'.equalsIgnoreCase(hm.getHeader(i).getName())) {\n"
                        + "            hm.remove(i)\n"
                        + "        }\n"
                        + "    }\n"
                        + "}\n")).append("</stringProp>\n");
                xml.append("          </JSR223PreProcessor>\n");
                xml.append("          <hashTree/>\n");
            }
            boolean assertionWritten = multipartBody == null && uploadField == null
                    && appendResponseAssertion(xml, definition);
            if (assertionWritten) {
                xml.append("          <hashTree/>\n");
            }
            if (headers != null && !headers.isEmpty()) {
                xml.append("          <HeaderManager guiclass=\"HeaderPanel\" testclass=\"HeaderManager\" "
                        + "testname=\"Captured headers\" enabled=\"true\">\n");
                xml.append("            <collectionProp name=\"HeaderManager.headers\">\n");
                for (java.util.Map.Entry<String, String> header : headers.entrySet()) {
                    String headerValue = header.getValue();
                    // A captured Authorization token is stale on replay (-> 401) and, being a
                    // sampler-level header, overrides the plan-level one; use the live token instead.
                    if ("authorization".equalsIgnoreCase(header.getKey()) && !login) {
                        headerValue = "Bearer ${accessToken}";
                    }
                    xml.append("              <elementProp name=\"\" elementType=\"Header\">\n");
                    xml.append("                <stringProp name=\"Header.name\">").append(escape(header.getKey()))
                            .append("</stringProp>\n");
                    xml.append("                <stringProp name=\"Header.value\">").append(escape(headerValue))
                            .append("</stringProp>\n");
                    xml.append("              </elementProp>\n");
                }
                xml.append("            </collectionProp>\n");
                xml.append("          </HeaderManager>\n");
                xml.append("          <hashTree/>\n");
            }
            if (login) {
                appendJsonExtractor(xml, "accessToken", "$.accessToken");
            }
            if (createdVar[index] != null) {
                appendJsonExtractor(xml, createdVar[index], "$.id", createdDefault[index]);
            }
            xml.append("        </hashTree>\n");
        }

        xml.append("      </hashTree>\n");
        xml.append("    </hashTree>\n");
        appendResultCollector(xml);
        xml.append("    <hashTree/>\n");
        xml.append("  </hashTree>\n");
        xml.append("</jmeterTestPlan>\n");
        return xml.toString();
    }

    /**
     * A create (POST) replayed with its captured {@code "name"} (or a camelCase {@code "...Name"}
     * field, e.g. {@code "deviceName"} - confirmed live on a real captured POST /api/v1/devices body,
     * which replayed the exact same static literal name every run and 400'd as "already exists" on
     * every run after the first) hits "already exists" (400/409). Also {@code "role"} - confirmed
     * live on a real captured POST /api/v1/roles body, whose label field is bare {@code "role"}, not
     * {@code "roleName"}, so it fell through this same check and 400'd as "already exists" on every
     * run after the first too. Keep the captured text but make it unique per run: a trailing
     * timestamp-like number is replaced by ${__time()}, otherwise ${__time()} is appended. The key
     * must end in a capital "Name", or be exactly "name" or "role" - deliberately excludes a
     * lowercase compound key like {@code "username"}, a real login/device credential field, never a
     * created record's label. Returns the body unchanged otherwise.
     */
    private static String uniqueNames(ApiDefinition definition, String body) {
        if (body == null || !"POST".equals(definition.method()) || isLoginApi(definition)) {
            return body;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\"(?:name|role|[A-Za-z]+Name)\"\\s*:\\s*\")([^\"]*?)(\\d{10,13})?(\")").matcher(body);
        // "role" is the record's own label ONLY on the roles create itself (POST .../roles). Anywhere
        // else it is a REFERENCE to an existing role's id - confirmed live: POST /onboarding/users
        // carries "role":"qc", and suffixing it ("qc1794822623139") made the server fail with 500
        // "invalid input syntax for type uuid". Never touch it there.
        String path = definition.samplePath() == null ? "" : definition.samplePath().toLowerCase(java.util.Locale.ROOT);
        boolean rolesCreate = path.replaceAll("/+$", "").endsWith("/roles");
        StringBuffer out = new StringBuffer();
        boolean changed = false;
        while (m.find()) {
            String base = m.group(2);
            if (base.contains("${") || (base.isBlank() && m.group(3) == null)
                    || (!rolesCreate && m.group(1).startsWith("\"role\""))) {
                m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(m.group()));
                continue;
            }
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    m.group(1) + base + "${__time()}" + m.group(4)));
            changed = true;
        }
        m.appendTail(out);
        return changed ? out.toString() : body;
    }

    private static final String MULTIPART_BOUNDARY = "----VigilXBoundary7MA4YWxkTrZu0gW";

    private static String buildMultipartBody(String captured) {
        String field = "file";
        String filename = "sample.txt";
        if (captured != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("name=\"([^\"]+)\"; filename=\"([^\"]*)\"").matcher(captured);
            if (m.find()) {
                field = m.group(1);
                filename = m.group(2).isBlank() ? filename : m.group(2);
            }
        }
        return "--" + MULTIPART_BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + field
                + "\"; filename=\"" + filename + "\"\r\nContent-Type: text/plain\r\n\r\nVigilX sample upload\r\n--"
                + MULTIPART_BOUNDARY + "--\r\n";
    }

    /** The captured multipart file field name ({@code name="..."; filename=...}), else {@code "file"}. */
    private static String multipartFieldName(String captured) {
        if (captured != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("name=\"([^\"]+)\"; filename=\"").matcher(captured);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "file";
    }

    private static String mimeTypeOf(String filePath) {
        String name = filePath.toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".gif")) {
            return "image/gif";
        }
        if (name.endsWith(".webp")) {
            return "image/webp";
        }
        if (name.endsWith(".svg")) {
            return "image/svg+xml";
        }
        return "image/jpeg";
    }

    private static void appendOrderedSampler(StringBuilder xml, int position, ApiDefinition definition,
                                             String scheme, boolean login, String pathOverride,
                                             String bodyOverride, java.util.Map<String, String> idSubstitutions,
                                             String uploadField, String uploadFilePath) {
        String host = definition.host() == null ? "" : definition.host();
        String domain = host.contains(":") ? host.substring(0, host.indexOf(':')) : host;
        // No explicit port: pin the scheme's own default, otherwise HTTP Request Defaults' port
        // (of the first host) leaks into samplers for other hosts/https and yields 404/400.
        String port = host.contains(":") ? host.substring(host.indexOf(':') + 1)
                : ("https".equalsIgnoreCase(scheme) ? "443" : "80");
        String path = (pathOverride != null ? pathOverride : definition.samplePath())
                + (definition.sampleQuery() == null || definition.sampleQuery().isBlank()
                        ? "" : "?" + definition.sampleQuery());
        String body = bodyOverride != null ? bodyOverride : definition.sampleRequestBody();
        if (body != null) {
            // The captured body was secret-masked on capture (password -> ********), which can never
            // authenticate on replay. The login sampler takes the real login password from the
            // plan's own ${loginPassword} variable; any other sampler whose body carries a masked
            // password (confirmed live: POST .../cameras/capabilities probes the real test camera's
            // own ONVIF credential, config.properties' device.creation.password) takes it from
            // ${devicePassword} instead - never the literal masked text, which 400s every time.
            String variable = login ? "loginPassword" : "devicePassword";
            body = body.replaceAll("(\"password\"\\s*:\\s*)\"\\*+\"", "$1\"\\${" + variable + "}\"");
        }
        if (idSubstitutions != null) {
            for (java.util.Map.Entry<String, String> sub : idSubstitutions.entrySet()) {
                path = path.replace(sub.getKey(), sub.getValue());
                if (body != null) {
                    body = body.replace(sub.getKey(), sub.getValue());
                }
            }
        }
        if (uploadField != null) {
            body = null;
        }
        xml.append("        <HTTPSamplerProxy guiclass=\"HttpTestSampleGui\" testclass=\"HTTPSamplerProxy\" "
                + "testname=\"").append(escape(position + ". " + definition.method() + " " + definition.samplePath()))
                .append("\" enabled=\"true\">\n");
        xml.append("          <stringProp name=\"HTTPSampler.domain\">").append(escape(domain)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.port\">").append(escape(port)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.protocol\">").append(escape(scheme)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.path\">").append(escape(path)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.method\">").append(escape(definition.method()))
                .append("</stringProp>\n");
        xml.append("          <boolProp name=\"HTTPSampler.follow_redirects\">true</boolProp>\n");
        xml.append("          <boolProp name=\"HTTPSampler.use_keepalive\">true</boolProp>\n");
        if (body != null && !body.isBlank()) {
            xml.append("          <boolProp name=\"HTTPSampler.postBodyRaw\">true</boolProp>\n");
            xml.append("          <elementProp name=\"HTTPsampler.Arguments\" elementType=\"Arguments\">\n");
            xml.append("            <collectionProp name=\"Arguments.arguments\">\n");
            xml.append("              <elementProp name=\"\" elementType=\"HTTPArgument\">\n");
            xml.append("                <boolProp name=\"HTTPArgument.always_encode\">false</boolProp>\n");
            xml.append("                <stringProp name=\"Argument.value\">").append(escape(body).replace("\r", "&#13;")).append("</stringProp>\n");
            xml.append("                <stringProp name=\"Argument.metadata\">=</stringProp>\n");
            xml.append("              </elementProp>\n");
            xml.append("            </collectionProp>\n");
            xml.append("          </elementProp>\n");
        }
        if (uploadField != null) {
            xml.append("          <boolProp name=\"HTTPSampler.DO_MULTIPART_POST\">true</boolProp>\n");
            xml.append("          <elementProp name=\"HTTPsampler.Files\" elementType=\"HTTPFileArgs\">\n");
            xml.append("            <collectionProp name=\"HTTPFileArgs.files\">\n");
            xml.append("              <elementProp name=\"").append(escape(uploadFilePath))
                    .append("\" elementType=\"HTTPFileArg\">\n");
            xml.append("                <stringProp name=\"File.path\">").append(escape(uploadFilePath))
                    .append("</stringProp>\n");
            xml.append("                <stringProp name=\"File.paramname\">").append(escape(uploadField))
                    .append("</stringProp>\n");
            xml.append("                <stringProp name=\"File.mimetype\">").append(escape(mimeTypeOf(uploadFilePath)))
                    .append("</stringProp>\n");
            xml.append("              </elementProp>\n");
            xml.append("            </collectionProp>\n");
            xml.append("          </elementProp>\n");
        }
        xml.append("        </HTTPSamplerProxy>\n");
    }

    /**
     * A real captured login call - {@code POST .../login} (e.g. {@code /auth/login}) - the same
     * shape {@link com.vigilx.apisecurity.execution.ApiAuthClient} calls. Never anything named
     * merely "auth" (a GET auth-status/refresh endpoint is not a login), and never a partial-name
     * accident: the path's own last segment must be exactly {@code login}.
     */
    private static boolean isLoginApi(ApiDefinition definition) {
        if (!"POST".equals(definition.method()) || definition.normalizedPath() == null) {
            return false;
        }
        String path = definition.normalizedPath().toLowerCase(java.util.Locale.ROOT);
        int lastSlash = path.lastIndexOf('/');
        String lastSegment = lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
        return "login".equals(lastSegment);
    }

    /**
     * One thread, one loop, no duration scheduler: the soak replay plan must execute EVERY captured
     * sampler exactly once, in order. The load-test thread group below is a time-boxed scheduler
     * (users/duration from config), which ended a 300+ sampler replay after ~30 seconds - confirmed
     * in the JMeter GUI, where it stopped around sampler 33.
     */
    private static void appendSinglePassThreadGroup(StringBuilder xml, String name) {
        xml.append("    <ThreadGroup guiclass=\"ThreadGroupGui\" testclass=\"ThreadGroup\" testname=\"")
                .append(escape(name)).append("\" enabled=\"true\">\n");
        xml.append("      <stringProp name=\"ThreadGroup.on_sample_error\">continue</stringProp>\n");
        xml.append("      <elementProp name=\"ThreadGroup.main_controller\" elementType=\"LoopController\" "
                + "guiclass=\"LoopControlPanel\" testclass=\"LoopController\" testname=\"Loop Controller\" "
                + "enabled=\"true\">\n");
        xml.append("        <boolProp name=\"LoopController.continue_forever\">false</boolProp>\n");
        xml.append("        <stringProp name=\"LoopController.loops\">1</stringProp>\n");
        xml.append("      </elementProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.num_threads\">1</stringProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.ramp_time\">1</stringProp>\n");
        xml.append("      <boolProp name=\"ThreadGroup.scheduler\">false</boolProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.duration\"></stringProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.delay\"></stringProp>\n");
        xml.append("      <boolProp name=\"ThreadGroup.same_user_on_next_iteration\">true</boolProp>\n");
        xml.append("    </ThreadGroup>\n");
    }

    private static void appendThreadGroup(StringBuilder xml, String name, LoadProfile profile) {
        xml.append("    <ThreadGroup guiclass=\"ThreadGroupGui\" testclass=\"ThreadGroup\" testname=\"")
                .append(escape(name)).append("\" enabled=\"true\">\n");
        xml.append("      <stringProp name=\"ThreadGroup.on_sample_error\">continue</stringProp>\n");
        xml.append("      <elementProp name=\"ThreadGroup.main_controller\" elementType=\"LoopController\" "
                + "guiclass=\"LoopControlPanel\" testclass=\"LoopController\" testname=\"Loop Controller\" "
                + "enabled=\"true\">\n");
        xml.append("        <boolProp name=\"LoopController.continue_forever\">false</boolProp>\n");
        xml.append("        <stringProp name=\"LoopController.loops\">-1</stringProp>\n");
        xml.append("      </elementProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.num_threads\">").append(profile.users()).append("</stringProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.ramp_time\">").append(profile.rampUpSeconds()).append("</stringProp>\n");
        xml.append("      <boolProp name=\"ThreadGroup.scheduler\">true</boolProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.duration\">").append(profile.durationSeconds()).append("</stringProp>\n");
        xml.append("      <stringProp name=\"ThreadGroup.delay\"></stringProp>\n");
        xml.append("      <boolProp name=\"ThreadGroup.same_user_on_next_iteration\">true</boolProp>\n");
        xml.append("    </ThreadGroup>\n");
    }

    private static void appendHttpDefaults(StringBuilder xml, String host, int port) {
        xml.append("        <ConfigTestElement guiclass=\"HttpDefaultsGui\" testclass=\"ConfigTestElement\" "
                + "testname=\"HTTP Request Defaults\" enabled=\"true\">\n");
        // JMeter's own "HTTP Request Defaults" element always carries an Arguments elementProp, even
        // empty - confirmed live (running this plan in the real JMeter GUI): without it, JMeter logs
        // "Property HTTPsampler.Arguments is unset for element ConfigTestElement@..." for this exact
        // element on load.
        xml.append("          <elementProp name=\"HTTPsampler.Arguments\" elementType=\"Arguments\" "
                + "guiclass=\"HTTPArgumentsPanel\" testclass=\"Arguments\" testname=\"User Defined Variables\" "
                + "enabled=\"true\">\n");
        xml.append("            <collectionProp name=\"Arguments.arguments\"/>\n");
        xml.append("          </elementProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.domain\">").append(escape(host)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.port\">").append(port).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.protocol\">http</stringProp>\n");
        xml.append("        </ConfigTestElement>\n");
    }

    private static void appendHeaderManager(StringBuilder xml) {
        xml.append("        <HeaderManager guiclass=\"HeaderPanel\" testclass=\"HeaderManager\" "
                + "testname=\"HTTP Header Manager\" enabled=\"true\">\n");
        xml.append("          <collectionProp name=\"HeaderManager.headers\">\n");
        // ${accessToken} - a real JMeter variable (seeded in TestPlan.user_defined_variables above,
        // refreshed by the login sampler's own JSON Extractor when the captured APIs include one) -
        // never a value baked in once at generation time, which is exactly what left every sampler
        // after login sending an empty/stale Authorization header (confirmed live).
        appendHeader(xml, "Authorization", "Bearer ${accessToken}");
        appendHeader(xml, "Accept", "application/json");
        appendHeader(xml, "instance", "web");
        // Only meaningful for the write methods this test plan can now include - a GET sampler
        // simply ignores it, so adding it unconditionally here changes nothing for GET.
        appendHeader(xml, "Content-Type", "application/json");
        xml.append("          </collectionProp>\n");
        xml.append("        </HeaderManager>\n");
    }

    private static void appendHeader(StringBuilder xml, String name, String value) {
        xml.append("            <elementProp name=\"\" elementType=\"Header\">\n");
        xml.append("              <stringProp name=\"Header.name\">").append(escape(name)).append("</stringProp>\n");
        xml.append("              <stringProp name=\"Header.value\">").append(escape(value)).append("</stringProp>\n");
        xml.append("            </elementProp>\n");
    }

    private static void appendConstantTimer(StringBuilder xml, int thinkTimeMs) {
        xml.append("        <ConstantTimer guiclass=\"ConstantTimerGui\" testclass=\"ConstantTimer\" "
                + "testname=\"Think Time\" enabled=\"true\">\n");
        xml.append("          <stringProp name=\"ConstantTimer.delay\">").append(thinkTimeMs).append("</stringProp>\n");
        xml.append("        </ConstantTimer>\n");
    }

    /**
     * One real CREATE -&gt; UPDATE sequence for one resource: the CREATE sampler carries its own real
     * captured body and a JSON Extractor that captures {@code $.id} from its real response into
     * {@code group.variableName()}; UPDATE (when the inventory actually captured one) uses that SAME
     * variable in place of whatever id it was originally captured with, wrapped in an If Controller
     * that only runs it when the id was actually captured this iteration - never a blind attempt
     * against an empty/unresolved variable, and never a fabricated id when CREATE itself failed or
     * returned no recognizable id. DELETE for this same resource is handled separately by
     * {@link #appendCrudDelete} - see its own javadoc for why.
     */
    private static void appendCrudCreateAndUpdate(StringBuilder xml, CrudGroup group) {
        ApiDefinition create = group.create();
        appendHttpSampler(xml, create, null);
        xml.append("        <hashTree>\n");
        // The paired closing hashTree is only emitted when appendResponseAssertion() actually wrote
        // an element (it writes nothing for a definition with no real captured status) - an
        // unconditional one here leaves an orphan <hashTree/> with no preceding element, which
        // corrupts the plan (confirmed live: JMeter's own XStream loader then throws "HeaderManager
        // cannot be cast to HashTree" trying to parse it).
        if (appendResponseAssertion(xml, create)) {
            xml.append("          <hashTree/>\n");
        }
        appendJsonExtractor(xml, group.variableName());
        xml.append("        </hashTree>\n");

        if (group.update() != null) {
            appendIfControllerWrapped(xml, group.variableName(), "UPDATE " + group.resourceName(), () -> {
                appendHttpSampler(xml, group.update(), group.variableName());
                xml.append("            <hashTree>\n");
                if (appendResponseAssertion(xml, group.update())) {
                    xml.append("              <hashTree/>\n");
                }
                xml.append("            </hashTree>\n");
            });
        }
    }

    /**
     * DELETE for one resource, emitted at the very end of the thread's iteration (by {@link #build}'s
     * own call site) rather than right after that same resource's CREATE/UPDATE - by explicit request:
     * confirmed live, a standalone sampler the grouper could not tie to any captured POST (so it still
     * carries its own original, now long-dead literal id) 404'd because an EARLIER lifecycle's DELETE
     * had already run and removed the one real resource this iteration created, before that unrelated
     * standalone sampler's turn came up later in the same flat sequence. Uses the exact same
     * {@code group.variableName()} If-Controller-guarded pattern every other chained step already
     * uses - never a blind attempt against an empty/unresolved variable.
     */
    private static void appendCrudDelete(StringBuilder xml, CrudGroup group) {
        if (group.delete() == null) {
            return;
        }
        appendIfControllerWrapped(xml, group.variableName(), "DELETE " + group.resourceName(), () -> {
            appendHttpSampler(xml, group.delete(), group.variableName());
            xml.append("            <hashTree>\n");
            if (appendResponseAssertion(xml, group.delete())) {
                xml.append("              <hashTree/>\n");
            }
            xml.append("            </hashTree>\n");
        });
    }

    /**
     * Extracts {@code $.id} from the CREATE sampler's own real JSON response into {@code variableName} -
     * the one real place a "newly created record id" can honestly come from. {@code match_numbers=1}
     * takes the first match only; when the response carries no {@code id} field at all, the variable
     * is simply left unset (JMeter's own default JSONPostProcessor behavior) - never a fabricated value.
     */
    private static void appendJsonExtractor(StringBuilder xml, String variableName) {
        appendJsonExtractor(xml, variableName, "$.id");
    }

    /**
     * Same as {@link #appendJsonExtractor(StringBuilder, String)} but for any JSONPath, not just the
     * CRUD chain's own {@code $.id} - used to extract the real login response's {@code accessToken}
     * (the exact field {@link com.vigilx.apisecurity.execution.ApiAuthClient} already parses) so every
     * sampler after the login one carries a real, freshly-observed token instead of a value baked in
     * once at generation time, which is stale/empty whenever this plan was built without a live REST
     * login (e.g. a soak run's own captured-APIs JMX).
     */
    private static void appendJsonExtractor(StringBuilder xml, String variableName, String jsonPathExpr) {
        appendJsonExtractor(xml, variableName, jsonPathExpr, null);
    }

    /** As above, with {@code defaultValue} used when the JSONPath finds no match (null = none). */
    private static void appendJsonExtractor(StringBuilder xml, String variableName, String jsonPathExpr,
                                            String defaultValue) {
        xml.append("          <JSONPostProcessor guiclass=\"JSONPostProcessorGui\" testclass=\"JSONPostProcessor\" "
                + "testname=\"Extract ").append(escape(variableName)).append("\" enabled=\"true\">\n");
        xml.append("            <stringProp name=\"JSONPostProcessor.referenceNames\">")
                .append(escape(variableName)).append("</stringProp>\n");
        xml.append("            <stringProp name=\"JSONPostProcessor.jsonPathExprs\">")
                .append(escape(jsonPathExpr)).append("</stringProp>\n");
        if (defaultValue != null && !defaultValue.isBlank()) {
            xml.append("            <stringProp name=\"JSONPostProcessor.defaultValues\">")
                    .append(escape(defaultValue)).append("</stringProp>\n");
        }
        xml.append("            <stringProp name=\"JSONPostProcessor.match_numbers\">1</stringProp>\n");
        xml.append("            <boolProp name=\"JSONPostProcessor.compute_concat\">false</boolProp>\n");
        xml.append("          </JSONPostProcessor>\n");
        xml.append("          <hashTree/>\n");
    }

    /**
     * Wraps {@code inner} (a full sampler+hashTree block, appended by the caller) in an If Controller
     * that only enters when {@code variableName} was actually resolved this iteration.
     *
     * <p>Deliberately queries {@code vars.get("name")} from inside the JavaScript rather than relying
     * on {@code ${name}} string substitution in the condition text: JMeter substitutes an undefined
     * variable reference with an empty string (not the literal unresolved {@code ${name}} token,
     * confirmed live - a plausible-looking but wrong idiom this class used before), which would make
     * an "is the substituted text still the literal name" check always true regardless of whether the
     * JSON Extractor actually ran. {@code vars.get(...)} returns real Java {@code null} when the
     * variable was never set, so checking for real {@code null} is reliable evidence the JSON
     * Extractor's referenced-name variable was never touched. That alone is not sufficient, though:
     * a JSON Extractor with no match sets the variable to an empty string rather than leaving it
     * {@code null} (confirmed live - real chained samples still fired with an empty id segment in
     * the URL using a {@code != null}-only check), so this also requires non-empty content.
     */
    private static void appendIfControllerWrapped(StringBuilder xml, String variableName, String label,
                                                   Runnable inner) {
        xml.append("        <IfController guiclass=\"IfControllerPanel\" testclass=\"IfController\" testname=\"If ")
                .append(escape(variableName)).append(" captured (").append(escape(label)).append(")\" enabled=\"true\">\n");
        String condition = "${__javaScript(vars.get(\"" + variableName + "\") != null && vars.get(\""
                + variableName + "\").length() > 0)}";
        xml.append("          <stringProp name=\"IfController.condition\">").append(escape(condition))
                .append("</stringProp>\n");
        xml.append("          <boolProp name=\"IfController.evaluateAll\">false</boolProp>\n");
        xml.append("        </IfController>\n");
        xml.append("        <hashTree>\n");
        inner.run();
        xml.append("        </hashTree>\n");
    }

    private static void appendHttpSampler(StringBuilder xml, ApiDefinition definition, String idVariableOverride) {
        String path = pathFor(definition, idVariableOverride)
                + (definition.sampleQuery() == null || definition.sampleQuery().isBlank()
                        ? "" : "?" + definition.sampleQuery());
        // Deliberately NOT "${var}" here: JMeter evaluates ${...} function/variable syntax inside a
        // sampler's own testname at run time, so a literal "(${var})" would never survive into the
        // real JTL label - it would show up resolved (the real captured id) or empty, different every
        // iteration, which is exactly what silently broke chained-sample aliasing before this fix. A
        // "[chained:var]" suffix contains no JMeter function syntax, so it always stays exactly as
        // written and the analyzer can match it back to this same literal string, every time.
        String name = idVariableOverride == null ? definition.method() + " " + definition.normalizedPath()
                : definition.method() + " " + definition.normalizedPath() + " [chained:" + idVariableOverride + "]";
        xml.append("        <HTTPSamplerProxy guiclass=\"HttpTestSampleGui\" testclass=\"HTTPSamplerProxy\" "
                + "testname=\"").append(escape(name)).append("\" enabled=\"true\">\n");
        xml.append("          <stringProp name=\"HTTPSampler.path\">").append(escape(path)).append("</stringProp>\n");
        xml.append("          <stringProp name=\"HTTPSampler.method\">").append(definition.method()).append("</stringProp>\n");
        xml.append("          <boolProp name=\"HTTPSampler.follow_redirects\">true</boolProp>\n");
        xml.append("          <boolProp name=\"HTTPSampler.use_keepalive\">true</boolProp>\n");
        // This test plan is no longer GET-only (by explicit, informed request): a POST/PUT/PATCH
        // carries its own real captured request body here, exactly as it was really observed - never
        // an invented/synthetic body. GET/DELETE (and any write with no real captured body) stay
        // body-less, exactly as before this existed.
        if (definition.hasSampleRequestBody()) {
            xml.append("          <boolProp name=\"HTTPSampler.postBodyRaw\">true</boolProp>\n");
            xml.append("          <elementProp name=\"HTTPsampler.Arguments\" elementType=\"Arguments\">\n");
            xml.append("            <collectionProp name=\"Arguments.arguments\">\n");
            xml.append("              <elementProp name=\"\" elementType=\"HTTPArgument\">\n");
            xml.append("                <boolProp name=\"HTTPArgument.always_encode\">false</boolProp>\n");
            xml.append("                <stringProp name=\"Argument.value\">")
                    .append(escape(definition.sampleRequestBody())).append("</stringProp>\n");
            xml.append("                <stringProp name=\"Argument.metadata\">=</stringProp>\n");
            xml.append("              </elementProp>\n");
            xml.append("            </collectionProp>\n");
            xml.append("          </elementProp>\n");
        }
        xml.append("        </HTTPSamplerProxy>\n");
    }

    /**
     * The real captured path, with its trailing {@code {id}} segment (the exact position
     * {@link com.vigilx.apisecurity.inventory.ApiNormalizer} identifies as a resource identifier)
     * replaced by {@code ${idVariable}} when this sampler is part of a CRUD chain - never any other
     * segment, and never touched at all when {@code idVariable} is {@code null} (every standalone
     * sampler keeps its own real captured path exactly as before this existed).
     */
    private static String pathFor(ApiDefinition definition, String idVariable) {
        if (idVariable == null) {
            return definition.samplePath();
        }
        int lastSlash = definition.samplePath().lastIndexOf('/');
        if (lastSlash < 0) {
            return definition.samplePath();
        }
        return definition.samplePath().substring(0, lastSlash + 1) + "${" + idVariable + "}";
    }

    /**
     * Enforces the exact status this API was really observed returning in the capture
     * ({@link ApiDefinition#sampleStatus()}) - a JSR223 PostProcessor, not a JMeter Response
     * Assertion. A definition with no real captured status (0 - never actually observed, only
     * inferred) gets no check at all: asserting against a status that was never really seen would be
     * inventing an expectation, not using one.
     *
     * <p>Confirmed live: a plain Response Assertion cannot be used for this. JMeter's own
     * HTTPSamplerProxy marks a sample {@code success=false} purely from its HTTP status code (any
     * code &gt;= 400) the moment the response comes back - BEFORE any assertion runs - and the
     * documented element execution order for one sampler is Pre-Processors -&gt; Timers -&gt; Sampler
     * -&gt; Post-Processors -&gt; Assertions -&gt; Listeners: assertions run LAST and can only turn an
     * already-successful sample unsuccessful, never the reverse. So a captured API that legitimately
     * returns e.g. 400/404/409 (a validation error, a lookup miss, a conflict check - all real,
     * intentional captured behavior) kept showing up as a failed row in the JTL - with no assertion
     * failure message at all, since the assertion itself matched fine - purely because of that base
     * sampler verdict no assertion could undo. A JSR223 PostProcessor is the one element type that
     * can: it calls {@code prev.setSuccessful(...)} directly, in both directions, so the final verdict
     * is exactly "real code == captured code" - nothing invented, nothing silently stuck at false.
     */
    private static boolean appendResponseAssertion(StringBuilder xml, ApiDefinition definition) {
        if (definition.sampleStatus() <= 0) {
            return false;
        }
        String expected = String.valueOf(definition.sampleStatus());
        String script = "if (String.valueOf(prev.getResponseCode()).equals(\"" + expected + "\")) { "
                + "prev.setSuccessful(true); } else { prev.setSuccessful(false); "
                + "prev.setResponseMessage(\"Expected status " + expected + " but got \" + "
                + "prev.getResponseCode()); }";
        xml.append("          <JSR223PostProcessor guiclass=\"TestBeanGUI\" testclass=\"JSR223PostProcessor\" "
                + "testname=\"Expected status ").append(expected).append("\" enabled=\"true\">\n");
        xml.append("            <stringProp name=\"cacheKey\">true</stringProp>\n");
        xml.append("            <stringProp name=\"filename\"></stringProp>\n");
        xml.append("            <stringProp name=\"parameters\"></stringProp>\n");
        xml.append("            <stringProp name=\"script\">").append(escape(script)).append("</stringProp>\n");
        xml.append("            <stringProp name=\"scriptLanguage\">groovy</stringProp>\n");
        xml.append("          </JSR223PostProcessor>\n");
        return true;
    }

    private static void appendResultCollector(StringBuilder xml) {
        xml.append("    <ResultCollector guiclass=\"SimpleDataWriter\" testclass=\"ResultCollector\" "
                + "testname=\"Simple Data Writer\" enabled=\"true\">\n");
        xml.append("      <boolProp name=\"ResultCollector.error_logging\">false</boolProp>\n");
        xml.append("      <objProp>\n");
        xml.append("        <name>saveConfig</name>\n");
        xml.append("        <value class=\"SampleSaveConfiguration\">\n");
        xml.append("          <time>true</time><latency>true</latency><timestamp>true</timestamp>\n");
        xml.append("          <success>true</success><label>true</label><code>true</code><message>true</message>\n");
        xml.append("          <threadName>true</threadName><dataType>false</dataType><encoding>false</encoding>\n");
        xml.append("          <assertions>true</assertions><subresults>false</subresults>\n");
        xml.append("          <responseData>false</responseData><samplerData>false</samplerData><xml>false</xml>\n");
        xml.append("          <fieldNames>true</fieldNames><responseHeaders>false</responseHeaders>\n");
        xml.append("          <requestHeaders>false</requestHeaders><responseDataOnError>false</responseDataOnError>\n");
        xml.append("          <saveAssertionResultsFailureMessage>true</saveAssertionResultsFailureMessage>\n");
        xml.append("          <assertionsResultsToSave>0</assertionsResultsToSave>\n");
        xml.append("          <bytes>true</bytes><sentBytes>true</sentBytes><threadCounts>true</threadCounts>\n");
        xml.append("          <idleTime>true</idleTime><connectTime>true</connectTime>\n");
        xml.append("        </value>\n");
        xml.append("      </objProp>\n");
        xml.append("      <stringProp name=\"filename\"></stringProp>\n");
        xml.append("    </ResultCollector>\n");
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
