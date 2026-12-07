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

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.FileSystemException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

public enum MirrorFailureReason {
  AUTHENTICATION, AUTHORIZATION, CONNECTION, TIMEOUT, TLS, REMOTE_NOT_FOUND,
  STORAGE, INTERNAL, CANCELLED, UNKNOWN, PROXY;

  public static MirrorFailureReason from(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException) {
        return TIMEOUT;
      }
      if (cause instanceof InterruptedException || cause instanceof CancellationException) {
        return CANCELLED;
      }
      if (cause instanceof SSLException) {
        return TLS;
      }
      if (cause instanceof ConnectException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException) {
        return CONNECTION;
      }
      if (cause instanceof FileSystemException) {
        return STORAGE;
      }
    }
    return UNKNOWN;
  }
}
