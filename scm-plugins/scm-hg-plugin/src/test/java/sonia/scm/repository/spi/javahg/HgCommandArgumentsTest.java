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
import org.junit.jupiter.api.Test;
import sonia.scm.ScmConstraintViolationException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class HgCommandArgumentsTest {

  @Test
  void shouldAttachOptionLikeValueToItsFlag() {
    AbstractCommand command = mock(AbstractCommand.class);

    HgCommandArguments.appendOption(command, "--rev", "--example=value");

    verify(command).cmdAppend("--rev=--example=value");
  }

  @Test
  void shouldRejectOptionLikeOperandAfterTrimming() {
    assertThatThrownBy(() -> HgCommandArguments.requireOperand(" --example", "branch"))
      .isInstanceOf(ScmConstraintViolationException.class);
  }

  @Test
  void shouldRejectNulInOptionValueBeforeAddingArgument() {
    AbstractCommand command = mock(AbstractCommand.class);

    assertThatThrownBy(() -> HgCommandArguments.appendOption(command, "--rev", "tip\0example"))
      .isInstanceOf(ScmConstraintViolationException.class);

    verifyNoInteractions(command);
  }
}
