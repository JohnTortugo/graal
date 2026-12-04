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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.util.UserError;

/**
 * Unit tests for how {@code --pgo=<dir>} lists the .iprof files of a directory, and for the bound
 * on how many it merges.
 */
public class PGOProfileDirectoryTest {

    /** The directory of the test, deleted after it. */
    private Path directory;

    @Before
    public void createDirectory() throws IOException {
        directory = Files.createTempDirectory("pgo-profile-directory");
    }

    @After
    public void deleteDirectory() throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    /** Creates {@code count} empty .iprof files, and one file of another kind, in the directory. */
    private void createProfiles(int count) throws IOException {
        for (int i = 0; i < count; i++) {
            Files.createFile(directory.resolve(String.format("run-%05d.iprof", i)));
        }
        Files.createFile(directory.resolve("notes.txt"));
    }

    /** A directory of MAX_DIRECTORY_PROFILES files is listed in name order, without other files. */
    @Test
    public void listsUpToTheBound() throws IOException {
        createProfiles(PGOProfileUseFeature.MAX_DIRECTORY_PROFILES);
        List<Path> profiles = PGOProfileUseFeature.listProfiles(directory.toString());
        Assert.assertEquals(PGOProfileUseFeature.MAX_DIRECTORY_PROFILES, profiles.size());
        Assert.assertEquals(directory.resolve("run-00000.iprof"), profiles.getFirst());
    }

    /** One file more than MAX_DIRECTORY_PROFILES fails the build, naming the directory. */
    @Test
    public void rejectsMoreFilesThanTheBound() throws IOException {
        createProfiles(PGOProfileUseFeature.MAX_DIRECTORY_PROFILES + 1);
        try {
            PGOProfileUseFeature.listProfiles(directory.toString());
            Assert.fail("expected a UserException for " + (PGOProfileUseFeature.MAX_DIRECTORY_PROFILES + 1) + " files");
        } catch (UserError.UserException e) {
            Assert.assertTrue(e.getMessage(), e.getMessage().contains(directory.toString()));
            Assert.assertTrue(e.getMessage(), e.getMessage().contains((PGOProfileUseFeature.MAX_DIRECTORY_PROFILES + 1) + " .iprof files"));
        }
    }
}
