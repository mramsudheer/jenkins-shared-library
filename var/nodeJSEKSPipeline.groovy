def call(Map configMap){ /* This will be called from \catalogue-unit-tests\Jenkinsfile */

    pipeline{
        agent{
            node{
                label 'roboshop'
            }
        }
        environment{
            appVersion = ""
            acc_id = "424848769611"
            region = "us-east-1"
            project = configMap.get("project")
            component = configMap.get("component")
        }
        options{
            timeout(time: 15, unit:'MINUTES' )
        }
        parameters {
            booleanParam(name: 'DEPLOY', defaultValue: false, description: 'Toggle this value')
        } 
        stages{
            stage('Read version'){
                steps{
                    script{
                        // Load and parse the JSON file
                        def packageJson = readJSON file: 'package.json'

                        // Access the Fields Directly
                        appVersion = packageJson.version
                        echo "Building version ${appVersion}"
                        //sh 'printenv | sort'
                    }
                }
            }
            stage('Install Dependencies'){// VMs Scanning
                steps{
                    script{
                        /*
                        npm install reads the \catalogue-unit-tests\package.json file in , 
                        calculates the dependency tree, and downloads all required 
                        open-source libraries into a newly created /home/ec2-user/jenkins-agent
                         folder inside the virtual machine.
                         */
                        sh """
                            npm install
                        """
                    }
                }
            }
            stage('Unit Tests'){//test cases are in \catalogue-unit-tests\test
                steps{
                    script{
                        /* When you run npm test, it looks inside the project's \catalogue-unit-tests\package.json file, 
                        finds the "scripts" object, and executes whatever command is assigned 
                        to the key "test". */
                        /*sh """
                            npm test 
                        """ */
                        def testResult = sh(script: 'npm test', returnStatus: true)
                        if (testResult != 0) {
                            utils.updateCommitStatus('failure', 'Unit tests failed', 'unit-tests')
                            error "Unit tests failed."
                        } else {
                            utils.updateCommitStatus('success', 'Unit tests passed', 'unit-tests')
                        }
                    }
                }
            }
            stage('SonarQube Analysis'){ // Code Scanning
                steps{
                    script{
                        def scannerHome = tool name: 'Sonar-8.0' //Agent configuration Name
                        withSonarQubeEnv('sonar-server') { // 'sonar-server' must match your Jenkins=>System Config name(this is for analysing and uploading to the server)
                            sh "${scannerHome}/bin/sonar-scanner" // This commands reads sonar-project.properties file
                        }
                    }
                }
            }
            stage("Quality Gate") { // Code Scanning
                steps {
                    timeout(time: 1, unit: 'HOURS') {
                        /*waitForQualityGate abortPipeline: true */
                        /* use the below code if u are using utils.grrovy, else enable abv line */
                        def qg = waitForQualityGate()
                            if (qg.status != 'OK') {
                                utils.updateCommitStatus('failure', "SonarQube quality gate failed: ${qg.status}", 'sonar-scan')
                                error "Quality gate failed: ${qg.status}"
                            } else {
                                utils.updateCommitStatus('success', 'SonarQube quality gate passed', 'sonar-scan')
                            }
                    }
                }
            }
            stage('Dependabot Security Check') { /* Library Scanning */
                /*steps {
                    withCredentials([string(credentialsId: 'github-token', variable: 'GITHUB_TOKEN')]) {
                        script {
                            def owner = 'mramsudheer'
                            def repo  = '${component}'

                            def response = sh(
                                script: """
                                    curl -s -w "\\n%{http_code}" \\
                                        -H "Authorization: Bearer ${GITHUB_TOKEN}" \\
                                        -H "Accept: application/vnd.github+json" \\
                                        -H "X-GitHub-Api-Version: 2022-11-28" \\
                                        "https://api.github.com/repos/${owner}/${repo}/dependabot/alerts?severity=high,critical&state=open&per_page=100"
                                """,
                                returnStdout: true
                            ).trim()

                            def parts      = response.tokenize('\n')
                            def httpStatus = parts[-1].trim()
                            def body       = parts[0..-2].join('\n')

                            if (httpStatus != '200') {
                                error "GitHub API call failed with HTTP ${httpStatus}. Check token permissions (security_events scope required).\nResponse: ${body}"
                            }

                            def alerts = readJSON text: body

                            if (alerts.size() == 0) {
                                echo " No HIGH or CRITICAL Dependabot alerts found. Pipeline continues."
                            } else {
                                echo "Found ${alerts.size()} HIGH/CRITICAL Dependabot alert(s):"
                                alerts.each { alert ->
                                    def pkg      = alert.security_vulnerability?.package?.name ?: 'unknown'
                                    def severity = alert.security_advisory?.severity?.toUpperCase() ?: 'UNKNOWN'
                                    def summary  = alert.security_advisory?.summary ?: 'No summary'
                                    def fixedIn  = alert.security_vulnerability?.first_patched_version?.identifier ?: 'No fix available'
                                    echo " [${severity}] ${pkg} — ${summary} (Fixed in: ${fixedIn})"
                                }
                                error "Pipeline failed: ${alerts.size()} HIGH/CRITICAL Dependabot alert(s) detected."
                            }
                        }
                    }
                }*/
                /* use the below code if u are using utils.grrovy, else enable abv line */
                steps {
                    script {
                        withCredentials([string(credentialsId: 'github-token', variable: 'GITHUB_TOKEN_SCAN')]) {
                            def repoUrl = sh(script: 'git remote get-url origin', returnStdout: true).trim()
                            def repoPath = repoUrl.replaceAll(/.*github\.com[\/:]/, '').replaceAll(/\.git$/, '')

                            def alertCount = sh(
                                script: """
                                    curl -sf \
                                        -H "Authorization: Bearer \$GITHUB_TOKEN_SCAN" \
                                        -H "Accept: application/vnd.github+json" \
                                        -H "X-GitHub-Api-Version: 2022-11-28" \
                                        "https://api.github.com/repos/${repoPath}/dependabot/alerts?state=open&per_page=100" \
                                    | jq '[.[] | select(.security_vulnerability.severity == "high" or .security_vulnerability.severity == "critical")] | length'
                                """,
                                returnStdout: true
                            ).trim()

                            if (alertCount.toInteger() > 0) {
                                utils.updateCommitStatus('failure', "${alertCount} HIGH/CRITICAL Dependabot alert(s) detected", 'library-scan')
                                error("Build aborted: ${alertCount} HIGH/CRITICAL Dependabot alert(s) detected. Resolve them before proceeding.")
                            }
                            utils.updateCommitStatus('success', 'Dependabot check passed — no HIGH/CRITICAL alerts', 'library-scan')
                            echo "Dependabot check passed — no HIGH or CRITICAL vulnerabilities found."
                        }
                    }
                }
            }
            stage('Build Docker Image'){
                steps{
                    /*script{
                        sh """
                            docker build -t ${component}:${appVersion} .
                        """
                    }*/
                    script{
                        withAWS(credentials: 'aws_credts', region: "${region}"){
                            // Commands here have AWS authentication
                            sh """
                                aws ecr get-login-password --region ${region} | docker login --username AWS --password-stdin  ${acc_id}.dkr.ecr.us-east-1.amazonaws.com
                                docker build -t ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion} .
                                docker push ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                            """
                        }
                    }
                }
            }
            stage('Trivy OS Scan') { /* Image Scanning */
                steps {
                    /*script {
                        // Generate table report
                        sh """
                            trivy image \
                                --scanners vuln \
                                --pkg-types os \
                                --severity HIGH,MEDIUM \
                                --format table \
                                --output trivy-os-report.txt \
                                --exit-code 0 \
                                ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                        """

                        // Print table to console
                        sh 'cat trivy-os-report.txt'

                        // Fail pipeline if vulnerabilities found
                        def scanResult = sh(
                            script: """
                                trivy image \
                                    --scanners vuln \
                                    --pkg-types os \
                                    --severity HIGH,MEDIUM \
                                    --format table \
                                    --exit-code 1 \
                                    --quiet \
                                    ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                            """,
                            returnStatus: true
                        )

                        if (scanResult != 0) {
                            error "Trivy found HIGH/MEDIUM OS vulnerabilities. Pipeline failed."
                        } else {
                            echo "No HIGH or MEDIUM OS vulnerabilities found. Pipeline continues."
                        }
                    }*/
                    /* use the below code if u are using utils.grrovy, else enable abv line */
                    script {
                        // Generate table report
                        sh """
                            trivy image \
                                --scanners vuln \
                                --pkg-types os \
                                --severity HIGH,MEDIUM \
                                --format table \
                                --output trivy-os-report.txt \
                                --exit-code 0 \
                                ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                        """

                        // Print table to console
                        sh 'cat trivy-os-report.txt'

                        // Fail pipeline if vulnerabilities found
                        def scanResult = sh(
                            script: """
                                trivy image \
                                    --scanners vuln \
                                    --pkg-types os \
                                    --severity HIGH,MEDIUM \
                                    --format table \
                                    --exit-code 1 \
                                    --quiet \
                                    ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                            """,
                            returnStatus: true
                        )

                        if (scanResult != 0) {
                            utils.updateCommitStatus('failure', 'Trivy OS scan: HIGH/MEDIUM vulnerabilities found', 'trivy-scan')
                            error "Trivy found HIGH/MEDIUM OS vulnerabilities. Pipeline failed."
                        } else {
                            utils.updateCommitStatus('success', 'Trivy OS scan passed — no HIGH/MEDIUM vulnerabilities', 'trivy-scan')
                            echo "No HIGH or MEDIUM OS vulnerabilities found. Pipeline continues."
                        }
                    }
                }
            }
            stage('Trivy Dockerfile Scan'){
                steps {
                    script {
                        sh """
                            trivy config \
                                --severity HIGH,MEDIUM \
                                --format table \
                                --output trivy-dockerfile-report.txt \
                                Dockerfile
                        """

                        sh 'cat trivy-dockerfile-report.txt'

                        def scanResult = sh(
                            script: """
                                trivy config \
                                    --severity HIGH,MEDIUM \
                                    --exit-code 1 \
                                    --format table \
                                    Dockerfile
                            """,
                            returnStatus: true
                        )

                        if (scanResult != 0) {
                            error "Trivy found HIGH/MEDIUM misconfigurations in Dockerfile. Pipeline failed."
                        } else {
                            echo "No HIGH or MEDIUM Dockerfile misconfigurations found. Pipeline continues."
                        }
                    }
                }
            }
            stage ('Push image to ECR'){
                steps {
                    /*script{
                            withAWS(credentials: 'aws-creds', region: "${region}") {
                                // Commands here have AWS authentication
                                sh """
                                    aws ecr get-login-password --region ${region} | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com
                                    docker push ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                                """
                            }
                    }*/
                    /* use the below code if u are using utils.grrovy, else enable abv line */
                    script {
                        try {
                            withAWS(credentials: 'aws-creds', region: "${region}") {
                                sh """
                                    aws ecr get-login-password --region ${region} | docker login --username AWS --password-stdin ${acc_id}.dkr.ecr.us-east-1.amazonaws.com
                                    docker push ${acc_id}.dkr.ecr.${region}.amazonaws.com/${project}/${component}:${appVersion}
                                """
                            }
                            utils.updateCommitStatus('success', "Image ${appVersion} pushed to ECR", 'push-image')
                        } catch (err) {
                            utils.updateCommitStatus('failure', 'Failed to push image to ECR', 'push-image')
                            throw err
                        }
                    }
                }
            } 
        }
        post {
            always{
                //Clean Workspace, Saves Disk Space, 

                //It ensures that the next time the job runs, 
                // it starts with a completely empty folder. 
                // This prevents old files from a previous run 
                // (like old compiled classes or cached config files) from interfering with the new build.

                //If your build handles sensitive data, certificates, or temporary credentials, 
                // cleanWs() ensures those files aren't left sitting on the build agent after 
                // the job is done.

                cleanWs() 
            }
        }
    }
}