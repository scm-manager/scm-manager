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

import org.javahg.Repository;
import org.javahg.commands.CommitCommand;

import static sonia.scm.repository.spi.javahg.HgCommandArguments.appendOption;

public final class HgCommitCommand extends CommitCommand {

  public HgCommitCommand(Repository repository) {
    super(repository);
  }

  @Override
  public void cmdAppend(String option, String value) {
    // Keep JavaHg's message setter so it records the message before execution.
    appendOption(this, option, value);
  }
}
