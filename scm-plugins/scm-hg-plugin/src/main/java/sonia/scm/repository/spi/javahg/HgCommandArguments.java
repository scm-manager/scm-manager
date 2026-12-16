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

package sonia.scm.repository.spi.javahg;

import org.javahg.internals.AbstractCommand;

import java.util.Objects;

import static sonia.scm.ScmConstraintViolationException.Builder.doThrow;

public final class HgCommandArguments {

  private HgCommandArguments() {
  }

  public static void appendOption(AbstractCommand command, String longOption, String value) {
    // Mercurial scans global options before it knows which arguments are option values.
    command.cmdAppend(longOption + "=" + requireArgument(value, longOption.substring(2)));
  }

  public static String requireOperand(String value, String property) {
    requireArgument(value, property);
    // JavaHg trims branch names before sending them to Mercurial.
    doThrow().violation("Mercurial operands must not start with a dash", property).when(value.trim().startsWith("-"));
    return value;
  }

  public static String requireArgument(String value, String property) {
    Objects.requireNonNull(value, property);
    // JavaHg uses NUL to delimit arguments in the command server protocol.
    doThrow().violation("Mercurial arguments must not contain NUL characters", property).when(value.indexOf('\0') >= 0);
    return value;
  }
}
