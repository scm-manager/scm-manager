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

package sonia.scm.repository.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.FileSystemException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class MirrorFailureReasonTest {

  @ParameterizedTest
  @MethodSource("recognizedFailures")
  void shouldClassifyRecognizedFailure(Throwable failure, MirrorFailureReason expectedReason) {
    assertThat(MirrorFailureReason.from(failure)).isEqualTo(expectedReason);
  }

  private static Stream<Arguments> recognizedFailures() {
    return Stream.of(
      Arguments.of(new SocketTimeoutException(), MirrorFailureReason.TIMEOUT),
      Arguments.of(new TimeoutException(), MirrorFailureReason.TIMEOUT),
      Arguments.of(new InterruptedException(), MirrorFailureReason.CANCELLED),
      Arguments.of(new CancellationException(), MirrorFailureReason.CANCELLED),
      Arguments.of(new SSLException("handshake failed"), MirrorFailureReason.TLS),
      Arguments.of(new ConnectException(), MirrorFailureReason.CONNECTION),
      Arguments.of(new UnknownHostException(), MirrorFailureReason.CONNECTION),
      Arguments.of(new NoRouteToHostException(), MirrorFailureReason.CONNECTION),
      Arguments.of(new FileSystemException("repository"), MirrorFailureReason.STORAGE)
    );
  }

  @Test
  void shouldClassifyWrappedTlsFailure() {
    IOException failure = new IOException(new SSLException("handshake failed"));

    assertThat(MirrorFailureReason.from(failure)).isEqualTo(MirrorFailureReason.TLS);
  }

  @Test
  void shouldReturnUnknownWhenNoCauseIsRecognized() {
    IOException failure = new IOException(new IllegalStateException());

    assertThat(MirrorFailureReason.from(failure)).isEqualTo(MirrorFailureReason.UNKNOWN);
  }
}
