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

import React from "react";
import { render, screen } from "@testing-library/react";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
import Overview from "./Overview";

vi.mock("@scm-manager/ui-api", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@scm-manager/ui-api")>()),
  useNamespaceAndNameContext: () => ({ setNamespace: vi.fn() }),
  useNamespaces: () => ({ data: { _embedded: { namespaces: [{ namespace: "team" }] } } }),
  useRepositories: () => ({
    data: {
      page: 0,
      pageTotal: 3,
      _links: { next: { href: "/next" } },
      _embedded: { repositories: [{ namespace: "team", name: "example" }] },
    },
  }),
}));

vi.mock("@scm-manager/ui-core", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@scm-manager/ui-core")>()),
  LinkButton: Link,
  KeyboardIterator: React.Fragment,
  KeyboardSubIterator: React.Fragment,
}));

vi.mock("@scm-manager/ui-components", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@scm-manager/ui-components")>()),
  OverviewPageActions: () => null,
}));

vi.mock("../components/list", () => ({ default: () => null }));

describe("repository overview pagination", () => {
  it.each(["/repos/team", "/repos"])("keeps the active filters when paging from %s", (path) => {
    render(
      <MemoryRouter initialEntries={[`${path}?q=example`]}>
        <Routes>
          <Route path="/repos/:namespace?" element={<Overview />} />
        </Routes>
      </MemoryRouter>,
    );

    expect(screen.getByRole("link", { name: "paginator.next" }).getAttribute("href")).toBe(`${path}/2?q=example`);
    expect(screen.getByRole("link", { name: "3" }).getAttribute("href")).toBe(`${path}/3?q=example`);
  });
});
