// Follow-up milestone: direct Jenkins build. Needs an agent with JDK 21 and Maven 3.9 (or mise) on its PATH.
// Same command as CI and local builds; no GitHub Actions context or release credentials required.
// The default Declarative checkout builds exactly the revision (or pull-request merge) Jenkins selected.
// Release-style versions (1.<depth>.v<sha>) need full history: configure the job's SCM source not to clone shallow.
pipeline {
    agent any
    stages {
        stage('Verify') {
            steps {
                sh 'mvn -B -ntp clean verify'
            }
        }
    }
    post {
        always {
            junit testResults: 'target/surefire-reports/*.xml', allowEmptyResults: true
            archiveArtifacts artifacts: 'target/*.hpi', allowEmptyArchive: true, fingerprint: true
        }
    }
}
