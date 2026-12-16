/*
 * Copyright (c) 2020 - present Cloudogu GmbH
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, version 3.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see https://www.gnu.org/licenses/.
 */

package sonia.scm.repository.spi;

import sonia.scm.ScmConstraintViolationException.Builder;

import java.io.File;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static sonia.scm.ScmConstraintViolationException.Builder.doThrow;

final class HgFileArgument {

  private HgFileArgument() {
  }

  static String literalPath(String path) {
    Path relativePath;
    try {
      // Path.of rejects NUL, which separates arguments in the Mercurial command server protocol.
      relativePath = Path.of(path).normalize();
    } catch (InvalidPathException e) {
      pathViolation().when(true);
      throw e;
    }

    pathViolation().when(relativePath.getRoot() != null || relativePath.startsWith("..") || relativePath.toString().isEmpty());

    // JavaHg runs from the repository root. The prefix keeps the argument a plain
    // filename even when it begins with a dash or a Mercurial pattern name.
    return "./" + relativePath.toString().replace(File.separatorChar, '/');
  }

  private static Builder pathViolation() {
    return doThrow().violation("Expected a repository-relative file path", "path");
  }
}
