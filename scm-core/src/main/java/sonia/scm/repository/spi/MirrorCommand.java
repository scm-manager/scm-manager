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

import io.micrometer.core.instrument.Tags;
import sonia.scm.repository.Repository;
import sonia.scm.repository.api.MirrorCommandResult;

/**
 * @since 2.19.0
 */
public interface MirrorCommand {

  /**
   * Use this prefix for your additional metrics regarding mirrors.
   * @since 4.0.0
   */
  String METRICS_PREFIX = "scm.repository.mirror.sync.";

  /**
   * Creates the basic tags that should be used in additional metrics regarding mirror repositories.
   * @since 4.0.0
   */
  static Tags metricsRepositoryTags(Repository repository) {
    return Tags.of(
      "repository_namespace", repository.getNamespace(),
      "repository_name", repository.getName(),
      "repository_type", repository.getType()
    );
  }

  MirrorCommandResult mirror(MirrorCommandRequest mirrorCommandRequest);

  /**
   * Synchronizes using the source URL in the request. Implementations advertising
   * {@link sonia.scm.repository.Feature#MIRROR_SOURCE_URL_CHANGE} support different source URLs
   * between updates, applying their ordinary synchronization and filter rules.
   */
  MirrorCommandResult update(MirrorCommandRequest mirrorCommandRequest);
}
