/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.hosted.pgo;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.hosted.pgo.IprofParser.ConditionalEntry;
import com.oracle.svm.hosted.pgo.IprofParser.ContextFrame;
import com.oracle.svm.hosted.pgo.IprofParser.IprofFormatException;
import com.oracle.svm.hosted.pgo.IprofParser.ProfileMethod;
import com.oracle.svm.hosted.pgo.IprofParser.ParsedIprofProfile;
import com.oracle.svm.hosted.pgo.IprofProfileMerger.WeightedProfile;

/**
 * Unit tests for {@link IprofProfileMerger}: ids are remapped across files, counts are added with
 * their weights, monitor profiles are kept only when every input recorded them, and the sampling
 * overlap compares runs.
 */
public class IprofProfileMergerTest {

    /**
     * The first of two profiles of the same program. {@link #SECOND_RUN} gives the same types and
     * methods other ids, and adds the type {@code com.example.Other} and the method {@code qux}.
     */
    private static final String FIRST_RUN = "{\"version\":\"1.1.0\"," +
                    "\"types\":[{\"id\":4,\"name\":\"int\"},{\"id\":8,\"name\":\"void\"},{\"id\":100,\"name\":\"com.example.Foo\"},{\"id\":101,\"name\":\"com.example.Impl\"}]," +
                    "\"methods\":[{\"id\":1,\"name\":\"bar\",\"signature\":[100,8,4]},{\"id\":2,\"name\":\"baz\",\"signature\":[100,4]}]," +
                    "\"conditionalProfiles\":[{\"ctx\":\"1:9\",\"records\":[20,0,10,53,1,1]}]," +
                    "\"callCountProfiles\":[{\"ctx\":\"2:0<1:30\",\"records\":[100]}]," +
                    "\"virtualInvokeProfiles\":[{\"ctx\":\"1:40\",\"records\":[101,7]}]," +
                    "\"samplingProfiles\":[{\"ctx\":\"2:5<1:30\",\"records\":[3]}]," +
                    "\"monitorProfiles\":[{\"ctx\":\"0:0\",\"records\":[101,7]}]}";
    /** The second profile of the program of {@link #FIRST_RUN}, with different ids. */
    private static final String SECOND_RUN = "{\"version\":\"1.1.0\"," +
                    "\"types\":[{\"id\":0,\"name\":\"com.example.Impl\"},{\"id\":1,\"name\":\"com.example.Foo\"},{\"id\":2,\"name\":\"void\"},{\"id\":3,\"name\":\"int\"},{\"id\":5,\"name\":\"com.example.Other\"}]," +
                    "\"methods\":[{\"id\":7,\"name\":\"baz\",\"signature\":[1,3]},{\"id\":8,\"name\":\"bar\",\"signature\":[1,2,3]},{\"id\":9,\"name\":\"qux\",\"signature\":[5,2]}]," +
                    "\"conditionalProfiles\":[{\"ctx\":\"8:9\",\"records\":[20,0,5,53,1,9]},{\"ctx\":\"9:3\",\"records\":[6,0,1,8,1,1]}]," +
                    "\"callCountProfiles\":[{\"ctx\":\"7:0<8:30\",\"records\":[50]}]," +
                    "\"virtualInvokeProfiles\":[{\"ctx\":\"8:40\",\"records\":[0,1,5,2]}]," +
                    "\"samplingProfiles\":[{\"ctx\":\"7:5<8:30\",\"records\":[1]},{\"ctx\":\"9:3\",\"records\":[4]}]," +
                    "\"monitorProfiles\":[{\"ctx\":\"0:0\",\"records\":[0,1,5,2]}]}";

    private static ParsedIprofProfile parse(String json) throws IOException {
        return new IprofParser().parse(new StringReader(json));
    }

    /** The id in {@code profile} of the method named {@code name}. */
    private static int methodId(ParsedIprofProfile profile, String name) {
        return profile.methodsById().values().stream().filter(m -> m.name().equals(name)).map(ProfileMethod::methodId).findFirst().orElseThrow();
    }

    /** The id in {@code profile} of the type named {@code name}. */
    private static int typeId(ParsedIprofProfile profile, String name) {
        return profile.typeNamesById().entrySet().stream().filter(e -> e.getValue().equals(name)).map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    /** A truncated stack and a complete one with the same frames are two entries, and a truncated one stays truncated. */
    @Test
    public void keepsTruncatedStacksApartFromCompleteOnes() throws IOException {
        String types = "\"types\":[{\"id\":4,\"name\":\"int\"},{\"id\":8,\"name\":\"void\"},{\"id\":100,\"name\":\"com.example.Foo\"}],";
        String methods = "\"methods\":[{\"id\":1,\"name\":\"bar\",\"signature\":[100,8,4]},{\"id\":2,\"name\":\"baz\",\"signature\":[100,4]}],";
        String first = "{\"version\":\"1.1.0\"," + types + methods + "\"samplingProfiles\":[{\"ctx\":\"2:5<1:30\",\"records\":[3],\"truncated\":true},{\"ctx\":\"2:5<1:30\",\"records\":[5]}]}";
        String second = "{\"version\":\"1.1.0\"," + types + methods + "\"samplingProfiles\":[{\"ctx\":\"2:5<1:30\",\"records\":[1],\"truncated\":true}]}";
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(parse(first), 1.0), new WeightedProfile(parse(second), 1.0)));

        Assert.assertEquals(2, merged.samplingEntries().size());
        Assert.assertEquals(4, merged.samplingEntries().stream().filter(e -> e.truncated()).findFirst().orElseThrow().count());
        Assert.assertEquals(5, merged.samplingEntries().stream().filter(e -> !e.truncated()).findFirst().orElseThrow().count());
    }

    @Test
    public void remapsIdentitiesAndAddsWeightedCounts() throws IOException {
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(parse(FIRST_RUN), 1.0), new WeightedProfile(parse(SECOND_RUN), 2.0)));

        Assert.assertEquals("1.1.0", merged.version());
        Assert.assertEquals(5, merged.typeNamesById().size());
        Assert.assertEquals(3, merged.methodsById().size());
        int bar = methodId(merged, "bar");
        int baz = methodId(merged, "baz");
        int qux = methodId(merged, "qux");
        ProfileMethod barDescriptor = merged.methodsById().get(bar);
        Assert.assertEquals(typeId(merged, "com.example.Foo"), barDescriptor.declaringTypeId());
        Assert.assertEquals(typeId(merged, "void"), barDescriptor.returnTypeId());
        Assert.assertArrayEquals(new int[]{typeId(merged, "int")}, barDescriptor.parameterTypeIds());

        /* Branch counts: 10 + 2*5 and 1 + 2*9; the second file's extra site survives untouched. */
        Assert.assertEquals(2, merged.conditionalEntries().size());
        Assert.assertArrayEquals(new long[]{20, 0, 20, 53, 1, 19}, merged.conditionalEntries().stream().filter(e -> e.context().equals(List.of(new ContextFrame(bar, 9)))).findFirst().orElseThrow()
                        .records());
        Assert.assertArrayEquals(new long[]{6, 0, 2, 8, 1, 2}, merged.conditionalEntries().stream().filter(e -> e.context().equals(List.of(new ContextFrame(qux, 3)))).findFirst().orElseThrow()
                        .records());

        Assert.assertEquals(1, merged.callCountEntries().size());
        Assert.assertEquals(List.of(new ContextFrame(baz, 0), new ContextFrame(bar, 30)), merged.callCountEntries().get(0).context());
        Assert.assertEquals(200, merged.callCountEntries().get(0).count());

        Assert.assertEquals(1, merged.virtualInvokeEntries().size());
        long[] receivers = merged.virtualInvokeEntries().get(0).records();
        Assert.assertEquals(4, receivers.length);
        Assert.assertEquals(typeId(merged, "com.example.Impl"), (int) receivers[0]);
        Assert.assertEquals(7 + 2 * 1, receivers[1]);
        Assert.assertEquals(typeId(merged, "com.example.Other"), (int) receivers[2]);
        Assert.assertEquals(2 * 2, receivers[3]);

        Assert.assertEquals(2, merged.samplingEntries().size());
        Assert.assertEquals(3 + 2 * 1, merged.samplingEntries().stream().filter(e -> e.context().size() == 2).findFirst().orElseThrow().count());

        Assert.assertTrue(merged.monitorProfilesRecorded());
        Assert.assertEquals(1, merged.monitorEntries().size());
        long[] monitors = merged.monitorEntries().get(0).records();
        Assert.assertEquals(4, monitors.length);
        Assert.assertEquals(typeId(merged, "com.example.Impl"), (int) monitors[0]);
        Assert.assertEquals(7 + 2 * 1, monitors[1]);
        Assert.assertEquals(typeId(merged, "com.example.Other"), (int) monitors[2]);
        Assert.assertEquals(2 * 2, monitors[3]);
    }

    /**
     * Two copies of SECOND_RUN at weight 0.1: only the ratio of the weights matters, so neither is
     * scaled, and its monitor counts 1 and 2 add up to 2 and 4 instead of rounding to 0.
     */
    @Test
    public void positiveMonitorCountsSurviveFractionalWeights() throws IOException {
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(parse(SECOND_RUN), 0.1), new WeightedProfile(parse(SECOND_RUN), 0.1)));
        long[] records = merged.monitorEntries().getFirst().records();

        Assert.assertTrue(merged.monitorProfilesRecorded());
        Assert.assertEquals(4, records.length);
        Assert.assertEquals(2, records[1]);
        Assert.assertEquals(4, records[3]);
    }

    /**
     * A profile with weight 0.4 merged with one of weight 1: its count-1 stacks keep count 1, and
     * the other profile counts 1 / 0.4 = 2.5 times as much, so its stack of 5 samples counts 13
     * (12.5 rounded). Scaling the first profile by 0.4 would round its stacks to 0.
     */
    @Test
    public void countOneStacksSurviveWeightBelowOne() throws IOException {
        ParsedIprofProfile light = parse(samplingProfile("\"ctx\":\"0:1\",\"records\":[1]},{\"ctx\":\"0:2\",\"records\":[1]"));
        ParsedIprofProfile heavy = parse(samplingProfile("\"ctx\":\"0:3\",\"records\":[5]"));
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(light, 0.4), new WeightedProfile(heavy, 1.0)));

        Assert.assertEquals(3, merged.samplingEntries().size());
        Assert.assertEquals(1, sampleCount(merged, 1));
        Assert.assertEquals(1, sampleCount(merged, 2));
        Assert.assertEquals(13, sampleCount(merged, 3));
    }

    /**
     * A branch with the counts (1, 2) in a profile of weight 0.3, merged with a profile of weight 1
     * that does not have the branch: the branch keeps (1, 2). Scaling by 0.3 and rounding would
     * give (0, 1), a branch that is never taken one way.
     */
    @Test
    public void branchRatioSurvivesWeightBelowOne() throws IOException {
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(1, 2), 0.3), new WeightedProfile(parse(FIRST_RUN), 1.0)));
        ConditionalEntry branch = merged.conditionalEntries().stream().filter(e -> e.records()[0] == 10).findFirst().orElseThrow();

        Assert.assertArrayEquals(new long[]{10, 0, 1, 20, 1, 2}, branch.records());
    }

    /**
     * The scaled counts of one entry are added before they are rounded: two profiles of weight 1.5
     * against one of weight 1 add 1.5 + 1.5 = 3 for a count of 1 each, not 2 + 2.
     */
    @Test
    public void scaledCountsAreRoundedOncePerMergedEntry() throws IOException {
        ParsedIprofProfile once = parse(samplingProfile("\"ctx\":\"0:1\",\"records\":[1]"));
        ParsedIprofProfile other = parse(samplingProfile("\"ctx\":\"0:3\",\"records\":[1]"));
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(once, 1.5), new WeightedProfile(once, 1.5), new WeightedProfile(other, 1.0)));

        Assert.assertEquals(3, sampleCount(merged, 1));
        Assert.assertEquals(1, sampleCount(merged, 3));
    }

    /** The sample count of the one-frame stack at {@code bci} in {@code profile}. */
    private static long sampleCount(ParsedIprofProfile profile, int bci) {
        return profile.samplingEntries().stream().filter(e -> e.context().getFirst().bci() == bci).findFirst().orElseThrow().count();
    }

    /** A profile of the method {@code run} whose {@code samplingProfiles} are {@code {entries}}. */
    private static String samplingProfile(String entries) {
        return "{\"version\":\"1.1.0\"," +
                        "\"types\":[{\"id\":0,\"name\":\"void\"},{\"id\":1,\"name\":\"com.example.Counter\"}]," +
                        "\"methods\":[{\"id\":0,\"name\":\"run\",\"signature\":[1,0]}]," +
                        "\"samplingProfiles\":[{" + entries + "}]}";
    }

    @Test
    public void mixedMonitorCategoryPresenceDisablesMergedMonitorProfile() throws IOException {
        String firstWithoutMonitors = FIRST_RUN.replace(",\"monitorProfiles\":[{\"ctx\":\"0:0\",\"records\":[101,7]}]", "");
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(parse(firstWithoutMonitors), 1.0), new WeightedProfile(parse(SECOND_RUN), 1.0)));

        Assert.assertFalse(merged.monitorProfilesRecorded());
        Assert.assertTrue(merged.monitorEntries().isEmpty());
    }

    /** The same run overlaps 1, different hot methods less, and a run without samples is undefined. */
    @Test
    public void overlapMatrixComparesEveryPairOfRuns() throws IOException {
        ParsedIprofProfile first = parse(FIRST_RUN);
        ParsedIprofProfile second = parse(SECOND_RUN);
        /* FIRST_RUN without its samplingProfiles section. */
        ParsedIprofProfile noSamples = parse(FIRST_RUN.substring(0, FIRST_RUN.indexOf(",\"samplingProfiles\"")) + "}");

        double[][] overlaps = IprofProfileMerger.samplingOverlaps(List.of(first, second, noSamples));
        Assert.assertEquals(1.0, overlaps[0][0], 1e-9);
        Assert.assertEquals(1.0, overlaps[1][1], 1e-9);
        Assert.assertTrue(Double.isNaN(overlaps[2][2]));
        /*
         * FIRST_RUN: bar 3, baz 3 (one stack). SECOND_RUN: bar 1, baz 1, qux 4. Shared share per method:
         * min(0.5, 1/6) * 2.
         */
        Assert.assertEquals(2.0 / 6.0, overlaps[0][1], 1e-9);
        Assert.assertEquals(overlaps[0][1], overlaps[1][0], 0.0);
        Assert.assertTrue(Double.isNaN(overlaps[0][2]) && Double.isNaN(overlaps[2][1]));
    }

    /** One weight for all counts keeps their ratios, so a single profile is not scaled. */
    @Test
    public void singleProfileIsReturnedAsIs() throws IOException {
        ParsedIprofProfile first = parse(FIRST_RUN);
        Assert.assertSame(first, IprofProfileMerger.merge(List.of(new WeightedProfile(first, 1.0))));
        Assert.assertSame(first, IprofProfileMerger.merge(List.of(new WeightedProfile(first, 2.0))));
    }

    @SuppressWarnings("unused")
    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveWeight() throws IOException {
        new WeightedProfile(parse(FIRST_RUN), 0.0);
    }

    @SuppressWarnings("unused")
    @Test(expected = IllegalArgumentException.class)
    public void rejectsInfiniteWeight() throws IOException {
        new WeightedProfile(parse(FIRST_RUN), Double.POSITIVE_INFINITY);
    }

    @SuppressWarnings("unused")
    @Test(expected = IllegalArgumentException.class)
    public void rejectsNaNWeight() throws IOException {
        new WeightedProfile(parse(FIRST_RUN), Double.NaN);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsEmptyInput() {
        IprofProfileMerger.merge(List.of());
    }

    @Test(expected = IprofFormatException.class)
    public void rejectsVersionMismatch() throws IOException {
        IprofProfileMerger.merge(List.of(new WeightedProfile(parse(FIRST_RUN), 1.0), new WeightedProfile(parse(SECOND_RUN.replace("1.1.0", "1.0.0")), 1.0)));
    }

    /** A count that fits in a {@code long} but does not after it is multiplied by its weight. */
    @Test(expected = IprofFormatException.class)
    public void rejectsWeightedCountOverflow() throws IOException {
        IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(Long.MAX_VALUE), 2.0), new WeightedProfile(conditionalCountProfile(1), 1.0)));
    }

    /**
     * 2^62 at weight 2 against weight 1 is 2^63, one more than a long holds. Converted to a double
     * first, the product compares equal to {@code Long.MAX_VALUE} and saturates to it.
     */
    @Test(expected = IprofFormatException.class)
    public void rejectsWeightedCountOverflowAtTwoToTheSixtyThird() throws IOException {
        IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(1L << 62), 2.0), new WeightedProfile(conditionalCountProfile(0), 1.0)));
    }

    /** 2^62 at weight 2 against weight 2 is not scaled, because only the ratio of the weights matters. */
    @Test
    public void equalWeightsDoNotScale() throws IOException {
        ParsedIprofProfile merged = IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(1L << 62), 2.0), new WeightedProfile(conditionalCountProfile(0), 2.0)));
        Assert.assertEquals(1L << 62, merged.conditionalEntries().getFirst().records()[2]);
    }

    /** Two counts of the same successor that fit in a {@code long} but not their sum. */
    @Test(expected = IprofFormatException.class)
    public void rejectsMergedCountOverflow() throws IOException {
        IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(Long.MAX_VALUE), 1.0), new WeightedProfile(conditionalCountProfile(1), 1.0)));
    }

    /**
     * Each merged successor count fits in a {@code long}, but the two successors of the branch do
     * not when added up.
     */
    @Test(expected = IprofFormatException.class)
    public void rejectsMergedTotalOverflowAcrossSuccessors() throws IOException {
        IprofProfileMerger.merge(List.of(new WeightedProfile(conditionalCountProfile(Long.MAX_VALUE, 0), 1.0), new WeightedProfile(conditionalCountProfile(0, Long.MAX_VALUE), 1.0)));
    }

    /** Each merged count fits in a long, but the counts of the merged section do not when added up. */
    @Test(expected = IprofFormatException.class)
    public void rejectsMergedSectionWhoseCountsOverflowWhenAddedUp() throws IOException {
        String twoCallCounts = "{\"version\":\"1.1.0\"," +
                        "\"types\":[{\"id\":0,\"name\":\"void\"},{\"id\":1,\"name\":\"com.example.Counter\"}]," +
                        "\"methods\":[{\"id\":0,\"name\":\"run\",\"signature\":[1,0]},{\"id\":1,\"name\":\"step\",\"signature\":[1,0]}]," +
                        "\"callCountProfiles\":[{\"ctx\":\"0:0\",\"records\":[3000000000000000000]},{\"ctx\":\"1:0\",\"records\":[3000000000000000000]}]}";
        IprofProfileMerger.merge(List.of(new WeightedProfile(parse(twoCallCounts), 1.0), new WeightedProfile(parse(twoCallCounts), 1.0)));
    }

    /**
     * A profile with one IfNode branch whose first successor has the count {@code count} and whose
     * second successor has count 0.
     */
    private static ParsedIprofProfile conditionalCountProfile(long count) throws IOException {
        return conditionalCountProfile(count, 0);
    }

    /**
     * A profile with one IfNode branch whose two successors have the counts {@code first} and
     * {@code second}.
     */
    private static ParsedIprofProfile conditionalCountProfile(long first, long second) throws IOException {
        return parse("{\"version\":\"1.1.0\"," +
                        "\"types\":[{\"id\":0,\"name\":\"void\"},{\"id\":1,\"name\":\"com.example.Counter\"}]," +
                        "\"methods\":[{\"id\":0,\"name\":\"run\",\"signature\":[1,0]}]," +
                        "\"conditionalProfiles\":[{\"ctx\":\"0:1\",\"records\":[10,0," + first + ",20,1," + second + "]}]}");
    }
}
