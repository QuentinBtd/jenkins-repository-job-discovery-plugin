// The Jenkinsfile owns its parameters; post-sync builds pass updatePipelineOnly=true.
pipeline {
    agent any
    parameters {
        booleanParam(name: 'updatePipelineOnly', defaultValue: false,
                description: 'Only refresh job properties, skip business stages')
    }
    stages {
        stage('Update pipeline') {
            steps {
                echo "updatePipelineOnly=${params.updatePipelineOnly}"
            }
        }
        stage('Renovate') {
            when { expression { !params.updatePipelineOnly } }
            steps {
                echo 'BUSINESS: running renovate'
            }
        }
    }
}
