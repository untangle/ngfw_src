Ext.define('Ung.config.administration.view.Google', {
    extend: 'Ext.panel.Panel',
    alias: 'widget.config-administration-google',
    itemId: 'google',
    title: 'Google'.t(),
    withValidation: false,
    referenceHolder: true,
    viewModel: {
        data: {
            secretEditing: false,
            secretChanged: false
        },
        formulas: {
            cpOauthSecretDisplay: function (get) {
                var redacted = get('adminSettings.cpOAuthClientSecretRedacted');
                var imported = get('cpOauthImported');
                if (get('secretEditing') && get('secretChanged')) { return 'Client secret change - pending Save'.t(); }
                if (imported) { return 'Imported client secret - pending Save'.t(); }
                return redacted ? redacted : 'No client secret configured'.t();
            },
            cpOauthSecretInputVisible: function (get) {
                var mode = get('adminSettings.cpOAuthCredentialMode');
                var editing = get('secretEditing');
                return mode === 'CUSTOM' && editing;
            }
        }
    },
    bodyPadding: 10,
    scrollable: true,

    syncCaptivePortalOAuthPendingChanges: function () {
        var vm = this.getViewModel();
        var marker = this.down('#cpOauthPendingChanges');
        if (marker) {
            marker._isChanged = !!(vm.getParent().get('cpOauthImported') ||
                (vm.get('secretEditing') && vm.get('secretChanged')));
        }
    },

    syncCaptivePortalOAuthInputs: function () {
        var vm = this.getViewModel();
        var clientId = this.lookupReference('cpOauthClientId');
        var secret = this.lookupReference('cpOauthSecret');
        if (clientId.rendered) {
            vm.set('adminSettings.cpOAuthClientId', clientId.getValue());
        }
        if (secret.rendered) {
            secret.checkChange();
            vm.set('adminSettings.cpOAuthClientSecret', vm.get('secretEditing') && vm.get('secretChanged') ? secret.getValue() : null);
        }
    },

    validateCaptivePortalOAuth: function () {
        var vm = this.getViewModel();
        if (vm.get('adminSettings.cpOAuthCredentialMode') !== 'CUSTOM') { return true; }

        var fields = [{ field: this.lookupReference('cpOauthClientId'), label: 'Client ID'.t() }];
        var invalidFields = [];
        var hasSecret = !!vm.get('adminSettings.cpOAuthClientSecretRedacted') || vm.get('cpOauthImported');
        if (vm.get('secretEditing') && (vm.get('secretChanged') || !hasSecret)) {
            fields.push({ field: this.lookupReference('cpOauthSecret'), label: 'Client Secret'.t() });
        } else if (!hasSecret) {
            invalidFields.push({ label: 'Client Secret'.t(), error: 'Click Change to enter a client secret.'.t() });
        }
        fields.forEach(function (entry) {
            var errors = entry.field.getErrors();
            if (errors.length) {
                entry.field.markInvalid(errors);
                invalidFields.push({ label: entry.label, error: errors.join(' ') });
            } else {
                entry.field.clearInvalid();
            }
        });
        if (invalidFields.length) {
            Util.invalidFormToast(invalidFields);
            return false;
        }
        return true;
    },

    items:[{
        xtype: 'hiddenfield',
        itemId: 'cpOauthPendingChanges',
        submitValue: false
    }, {
        xtype: 'fieldset',
        title: 'Google Drive Connector'.t(),
        items: [{
            xtype: 'fieldset',
            name: 'fieldsetDriveDisabled',
            collapsible: false,
            border: 0,
            hidden: true,
             bind: {
                 hidden: '{googleDriveIsConfigured == true}',
             },
            items: [{
                xtype: 'component',
                html: 'The Google Connector is unconfigured.'.t(),
                margin: '10 0 0 0',
                style: {color:'red'},
                cls: 'warning'
            }, {
                xtype: "button",
                text: 'Configure Google Drive'.t(),
                iconCls: "fa fa-check-circle",
                margin: '10 0 10 0',
                handler: 'googleDriveConfigure'
            }]
        },{
            xtype: 'fieldset',
            name: 'fieldsetDriveEnabled',
            border: 0,
            collapsible: false,
            hidden: true,
             bind: {
                 hidden: '{googleDriveIsConfigured == false}',
             },
            items: [{
                xtype: 'component',
                html: 'The Google Connector is configured.'.t(),
                margin: '10 0 0 0',
                style: {color:'green'}
            }, {
                xtype: "button",
                text: 'Reconfigure Google Drive'.t(),
                iconCls: "fa fa-refresh",
                margin: '10 10 10 0',
                handler: 'googleDriveConfigure'
            }, {
                xtype: "button",
                text: "Disconnect Google Drive".t(),
                margin: '10 0 10 0',
                iconCls: "fa fa-ban",
                handler: 'googleDriveDisconnect'
            },
            {
                xtype: 'fieldset',
                layout: {
                    type: 'hbox'
                },
                items: [{
                    xtype: "textfield",
                    margin: '10',
                    emptyText: "No root directory entered".t(),
                    regex: /^[\w\. \/]+$/,
                    regexText: "The field can have only alphanumerics, spaces, or periods.".t(),
                    fieldLabel: "Optional Google Drive Root Directory".t(),
                    labelWidth: 220,
                    bind: '{googleSettings.googleDriveRootDirectory}',
                    autoEl: {
                        tag: 'div',
                        'data-qtip': "Root directory in Google Drive where app directories will be created. If not set, app directories will be created at the top level.".t()
                    }
                }, {
                    xtype: 'component',
                    html: 'Or',
                    margin: '15',
                    style: { fontSize: '12px', fontWeight: 500 }
                }, {
                    xtype: 'button',
                    text: 'Select Existing Directory'.t(),
                    itemId: 'selectDirButton',
                    margin: '10',
                    handler: 'handleSelectDirectory',
                }]
            }]
        }]
    }, {
        xtype: 'fieldset',
        title: 'Captive Portal'.t(),
        itemId: 'captive-portal-google',
        withValidation: false,
        items: [{
            xtype: 'component',
            margin: '2 0 10 10',
            html: 'The OAuth credentials selected here are used for Google sign-in through Captive Portal.'.t()
        }, {
            xtype: 'radiogroup',
            margin: '0 0 10 10',
            simpleValue: true,
            columns: 1,
            vertical: true,
            bind: '{adminSettings.cpOAuthCredentialMode}',
            items: [
                { boxLabel: '<strong>' + 'Default'.t() + '</strong>', inputValue: 'DEFAULT' },
                { boxLabel: '<strong>' + 'Custom'.t() + '</strong>', inputValue: 'CUSTOM' }
            ]
        }, {
            xtype: 'fieldset',
            border: false,
            disabled: true,
            bind: {
                disabled: '{adminSettings.cpOAuthCredentialMode !== "CUSTOM"}'
            },
            defaults: {
                labelWidth: 200,
                labelAlign: 'left',
                labelStyle: 'padding-left: 125px;'
            },
            items: [{
                xtype: 'textfield',
                reference: 'cpOauthClientId',
                fieldLabel: 'Client ID'.t(),
                emptyText: 'Enter client ID'.t(),
                allowBlank: false,
                allowOnlyWhitespace: false,
                maxLength: 256,
                regex: /^[A-Za-z0-9._\-]+$/,
                regexText: 'Enter a valid OAuth client ID.'.t(),
                width: 700,
                bind: '{adminSettings.cpOAuthClientId}'
            }, {
                xtype: 'fieldcontainer',
                fieldLabel: 'Client Secret'.t(),
                margin: '0 0 10 0',
                layout: { type: 'hbox', align: 'top' },
                bind: {
                    disabled: '{adminSettings.cpOAuthCredentialMode !== "CUSTOM"}'
                },
                items: [{
                    xtype: 'displayfield',
                    width: 280,
                    fieldStyle: 'min-height: 0;',
                    renderer: Ext.String.htmlEncode,
                    bind: {
                        value: '{cpOauthSecretDisplay}',
                        hidden: '{cpOauthSecretInputVisible}'
                    }
                }, {
                    xtype: 'textfield',
                    reference: 'cpOauthSecret',
                    inputType: 'password',
                    inputAttrTpl: 'autocomplete="new-password"',
                    emptyText: 'Enter new client secret'.t(),
                    allowBlank: false,
                    allowOnlyWhitespace: false,
                    width: 170,
                    hidden: true,
                    listeners: {
                        change: function (field, value) {
                            var panel = field.up('config-administration-google');
                            var vm = panel.getViewModel();
                            vm.set('secretChanged', vm.get('secretEditing') &&
                                (!Ext.isEmpty(value) || !!vm.get('adminSettings.cpOAuthEncryptedClientSecret')));
                            panel.syncCaptivePortalOAuthPendingChanges();
                        }
                    },
                    bind: {
                        value: '{adminSettings.cpOAuthClientSecret}',
                        hidden: '{!cpOauthSecretInputVisible}'
                    }
                }, {
                    xtype: 'button',
                    text: 'Change'.t(),
                    iconCls: 'fa fa-pencil',
                    margin: '0 0 0 10',
                    bind: {
                        hidden: '{cpOauthSecretInputVisible}'
                    },
                    handler: function (button) {
                        var panel = button.up('config-administration-google');
                        var vm = panel.getViewModel();
                        var editSecret = function () {
                            if (Util.isDestroyed(panel, vm)) { return; }
                            vm.set('adminSettings.cpOAuthClientSecret', null);
                            vm.set('secretChanged', false);
                            vm.set('secretEditing', true);
                            panel.syncCaptivePortalOAuthPendingChanges();
                            var secret = panel.lookupReference('cpOauthSecret');
                            if (secret) { secret.focus(); }
                        };
                        if (vm.get('cpOauthImported')) {
                            Ext.Msg.confirm('Change Client Secret'.t(),
                                'Entering a new client secret will override the imported secret when you save. Continue?'.t(),
                                function (choice) {
                                    if (choice === 'yes') { editSecret(); }
                                });
                        } else {
                            editSecret();
                        }
                    }
                }, {
                    xtype: 'button',
                    text: 'Cancel'.t(),
                    iconCls: 'fa fa-times',
                    margin: '0 0 0 10',
                    hidden: true,
                    bind: {
                        hidden: '{!cpOauthSecretInputVisible}'
                    },
                    handler: function (button) {
                        var panel = button.up('config-administration-google');
                        var vm = panel.getViewModel();
                        var secret = panel.lookupReference('cpOauthSecret');
                        vm.set('adminSettings.cpOAuthClientSecret', null);
                        vm.set('secretEditing', false);
                        if (secret) {
                            secret.setValue(null);
                            secret._initialValue = secret.getValue();
                            secret._isChanged = false;
                        }
                        vm.set('secretChanged', false);
                        panel.syncCaptivePortalOAuthPendingChanges();
                    }
                }]
            }, {
                xtype: 'fieldcontainer',
                hideEmptyLabel: false,
                margin: '0 0 10 0',
                layout: 'hbox',
                defaults: {
                    xtype: 'button',
                    margin: '0 10 0 0'
                },
                items: [
                    { text: 'Import'.t(), iconCls: 'fa fa-upload', handler: 'captivePortalOAuthImport' },
                    { text: 'Export'.t(), iconCls: 'fa fa-download', handler: 'captivePortalOAuthExport' }
                ]
            }]
        }]
    }]
});
