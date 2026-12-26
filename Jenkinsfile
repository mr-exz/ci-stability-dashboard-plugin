/*
 * ci.jenkins.io build, once the plugin is hosted in the jenkinsci organization: it builds every pull request,
 * and cd.yaml releases only after this build passed. Not used before hosting.
 * https://github.com/jenkins-infra/pipeline-library/blob/master/vars/buildPlugin.groovy
 */
buildPlugin(
  forkCount: '1C',
  useContainerAgent: true,
  configurations: [
    [platform: 'linux', jdk: 25],
    [platform: 'windows', jdk: 21],
])
