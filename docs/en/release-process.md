---
title: Release process
subtitle: This is all about how to release the core and plugins
displayToc: true
---

## How to release SCM-Manager core (Script)

The most easy way to release the core is to use the release script. This will guide you
through all necessary tasks.

Mind that the script does not care about `support` branches, so if you have one, take
the manual way described below!

Make sure you have no changes you want to keep! The script will clean up everything.

```bash
./release.sh
```

It will

- Clean up your repository with the latest revision of `develop`,
- Update the `CHANGELOG` file,
- Show you the changes it made,
- Ask you whether to proceed or not,
- Create a commit with the changes, and
- Create and push the release branch.

## Manual core release

To release a new version of SCM-Manager "manually", you have to do the following steps
(replace placeholders `<version>` accordingly, eg. with `2.1.0`):

### Check out default branch

Make sure you have no changes you want to keep!

```bash
git fetch && git checkout -f origin/develop && git clean -fd && git checkout -B develop
```

### Merge support branch

Check whether there is an integration branch for the previous release or bugfixes not merged into the develop branch. Merge them now.

```bash
git merge origin/support/<support branch>
```

### Update Changelog

The changelog must be updated to reflect the changes for the new release.
All unreleased changes are stored in the `gradle/changelog` directory.
The changelog can be updated with the `updateChangelog` gradle task.

```bash
export VERSION=$(./gradlew :updateChangelog | grep -oP "Using next version \K[0-9.]+")
echo About to release version $VERSION
```

The update changelog task will tell you the next version number.

Now we should manually check if the changelog looks good.

```bash
git diff CHANGELOG.md
```

If everything looks fine, we can remove the changelog directory.

### Create release branch, commit changes and push

```bash
git rm -rf gradle/changelog \
&& git add CHANGELOG.md \
&& git checkout -b release/$VERSION \
&& git commit -m "Adjust changelog for release $VERSION" \
&& git push origin release/$VERSION \
&& xdg-open "https://ecosystem.cloudogu.com/jenkins/view/SCMM/job/SCM/job/scm-manager/job/scm-manager/job/release%252F${VERSION}/"
```

### Wait for Jenkins build

Jenkins will

- update `gradle.properties` and `package.json`
- merge with master branch
- build and deploy everything
- set the new development version for the develop branch
- delete the release branch

### Make a party

## Hotfix Releases of SCM-Manager

To release a hotfix version of SCM-Manager (or in other words a version, that is not based on the current
`develop` branch but on an older tag), there is a bit more manual work to do and there is no one-fits-all
way, so consider each step carefully and don't take this as a copy-paste manual like the normal release.

### Create hotfix branch

To trigger the release, collect all the fixes on the support branch you want to create the hotfix for
(lets say, that's version `3.12.0` and therefore support branch `support/3.12.x`) and prepare the release like above:

```bash
# Store the support version as an env variable
export SUPPORT_VERSION=3.12.x
```

If there already is an existing support branch, switch to it:

```bash
git checkout support/${SUPPORT_VERSION}
```

Otherwise create one:

```bash
git checkout <the base commit for your support branch>
git checkout -b support/${SUPPORT_VERSION}
```

Now apply all you fixes if not done yet. If this is done, create a hotfix branch:

```
export HOTFIX_VERSION=$(./gradlew :updateChangelog | grep -oP "Using next version \K[0-9.]+")

# This should give you no new minor release, just a new patch version:
echo ${HOTFIX_VERSION}

# Check the new CHANGELOG.md
git diff

git checkout -b hotfix/${HOTFIX_VERSION}
```

Double check all this, for example by creating a diff with the latest version or by taking
a close look at the git history.

Now add the `CHANGELOG.md`, remove the yamls, and push the hotfix branch:

```bash
git rm -rf gradle/changelog \
&& git add CHANGELOG.md \
&& git commit -m "Adjust changelog for release ${HOTFIX_VERSION}" \
&& git push origin hotfix/${HOTFIX_VERSION} \
&& xdg-open "https://ecosystem.cloudogu.com/jenkins/view/SCMM/job/SCM/job/scm-manager/job/scm-manager/job/hotfix%252F${HOTFIX_VERSION}/"
```

Jenkins will build and release the versions, create the new tag, but **will not** update the `main` or
`develop` branches. So these updates come next.

### Update Branches

First, pull the new branches:

```bash
git pull
```

You should get an updated `hotfix` branch and the tag for the new version.

Update the support branch. This should be possible as a fast forward:

```bash
git checkout support/${SUPPORT_VERSION} \
&& git merge --ff-only hotfix/${HOTFIX_VERSION} \
&& ./gradlew setVersionToNextSnapshot fix \
&& git commit -am "Prepare for next development iteration" \
&& git push
```

Update the `main` branch.

```bash
git checkout main \
&& git merge --ff-only origin/main \
&& git merge ${HOTFIX_VERSION}
```

If there is a newer version available, you will get merge conflicts at least for versions in
- the `gradle.properties`,
- `package.json` files, and
- the `CHANGELOG.md`.

Resolve them, commit the merge, and push the new `main`:

```bash
git push origin main
```

Next update the `develop` branch and merge the `main` to make clear,
that there are no changes that all changes are part of the current `develop` state. Normally, this leads
to merge conflicts again, because the version on `develop` has been set to a new `SNAPSHOT`, while the version
of the hotfix has been updated to the new release version. So you have to merge all these conflicts manually.

```bash
git checkout develop \
&& git merge origin/develop \
&& git merge main
```

How these conflicts should be merged depends on the version that has been released:

- If it has been a hotfix for an older version, you could keep the SNAPSHOT versions and simply discard the
  released version.
- If there is no new minor or main version for the `develop` branch`, you should take the new version from the support branch
  based on the new hotfix version number using gradle: `./gradlew setVersionToNextSnapshot fix`. Commit these changes
  with `git commit -am "Prepare for next development iteration"`.

After all this is done, you can remove the hotfix branch:

```bash
git push -d origin hotfix/${HOTFIX_VERSION}
```

## How to release SCM-Manager plugins

To release a new version of a Plugin for SCM-Manager you have to do the following steps:

### Check out default branch

Make sure you have no changes you want to keep!

```bash
git fetch && git checkout -f origin/develop && git clean -fd && git checkout -B develop
```

### Merge support branch

Check whether there is an integration branch for the previous release or bugfixes not merged into the develop branch. Merge them now.

```bash
git merge origin/support/<support branch>
```

### Update SCM parent if necessary

If you need to update the parent of the plugin to a new release of SCM-Manager, change it now:

- `build.gradle`: `scmVersion`
- `package.json`: `dependencies.ui-plugins`

### Plugin dependencies

Check if all plugin dependencies are proper versions and not SNAPSHOT!

### Build, commit and push

This step is only needed, when you had to update the version in the prior step.
If the core version has not been increased, this step can be skipped.

```bash
./gradlew build \
&& git add yarn.lock build.gradle package.json \
&& git commit -m "Update to new version of SCM-Manager" \
&& git push origin develop
```

Wait for Jenkins to be green.

### Update Changelog

The changelog must be updated to reflect the changes for the new release.
All unreleased changes are stored in the `gradle/changelog` directory.
The changelog can be updated with the `updateChangelog` gradle task.

```bash
export VERSION=$(./gradlew :updateChangelog | grep -oP "Using next version \K[0-9.]+")
echo About to release version $VERSION
```

The task will tell you the next version number.

Now we should manually check if the changelog looks good.

```bash
git diff CHANGELOG.md
```

### Create, commit and push release branch

This step needs the `VERSION` set in the step above.

```bash
git rm -rf gradle/changelog \
&& git add CHANGELOG.md \
&& git checkout -b release/$VERSION \
&& git commit -m "Prepare release of $VERSION" \
&& git push origin release/$VERSION \
&& xdg-open "https://ecosystem.cloudogu.com/jenkins/view/SCMM/job/SCM/job/scm-manager-plugins/job/$(basename $(pwd))/job/release%252F${VERSION}/"
```

### Wait for Jenkins build

Jenkins will

- update versions in gradle.properties and package.json
- merge with master branch
- build and deploy everything
- set the new development version for the develop branch
- delete the release branch

### Attention: Creating new plugins
If you are creating a new plugin which doesn't exist in the SCM-Manager Plugin-Center yet, your plugin will not be shown after the release. 
First you have to create a `plugin.yml` in the website repository. 

Example: https://github.com/scm-manager/website/blob/master/content/plugins/scm-teamscale-plugin/plugin.yml

### Hotfix Release

The release of a hotfix version is still a partly manual process that requires some knowledge
of git and the versioning of SCM-Manager. Here is a helping hand as a guideline of how to release
a bugfix version of the latest release (for example a 2.x.1 after 2.x.0 has been released).
Mind that this process is only necessary, when there are commits on `develop` that shall **not** be
released, yet.

1. Checkout the tag of the release you want to create a bugfix release for (`git checkout <version to fix>`)
2. Create a hotfix branch for the new version (`git checkout -b hotfix/<new version>`)
3. Apply the changes upon this branch
4. Create the changelog either manually or by running `./gradlew :updateChangelog`
5. Delete the changelog yaml files and add the `CHANGELOG.md` (`git rm -rf gradle/changelog && git add CHANGELOG.md`)
6. Double check this all
7. Commit the changes and push the hotfix branch
8. Jenkins will build and release this hotfix with the given version

**Important Note:**
After the first successful run, a second will start and always fail.
This is due to the pipeline updating the tag version and commit / pushing this change to the hotfix branch.
This second build will always fail, but this second build has no impact on whether the release has been successful or not.

9. When Jenkins has finished, fetch the changes (and the new tag)
10. Merge this new Tag into `main` (or fast-forward `main` if possible) and push `main`
    (`git checkout main && git pull && git merge hotfix/<new version> && git push`)
11. Merge this commit into `develop` and resolve the conflicts
12. If the hotfix is based upon the latest release, set the version to the next snapshot (`./gradlew setVersionToNextSnapshot && ./gradlew fix`) and commit these changes

If the hotfix has been created for an older release, this process might be somewhat more complicated.
