/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

/* Apply the browser-local appearance preference on every route. */
angular.module('index').run(['$rootScope', 'preferenceService', function($rootScope, preferenceService) {
    var systemDark = window.matchMedia('(prefers-color-scheme: dark)');

    function applyTheme() {
        var mode = preferenceService.preferences.darkMode;
        document.documentElement.classList.toggle('dark-mode',
                mode === 'system' ? systemDark.matches : mode === true);
    }

    systemDark.addEventListener('change', applyTheme);
    $rootScope.$on('$destroy', function() {
        systemDark.removeEventListener('change', applyTheme);
    });

    $rootScope.$watch(function() {
        return preferenceService.preferences.darkMode;
    }, function(mode, previous) {
        applyTheme();
        if (mode !== previous)
            preferenceService.save();
    });
}]);
