<?php

declare(strict_types=1);

namespace App\Tests\Controller;

use App\Entity\User;
use Doctrine\ORM\EntityManagerInterface;
use Doctrine\ORM\Tools\SchemaTool;
use Symfony\Bundle\FrameworkBundle\KernelBrowser;
use Symfony\Bundle\FrameworkBundle\Test\WebTestCase;
use Symfony\Component\PasswordHasher\Hasher\UserPasswordHasherInterface;

final class CollectionLoginTest extends WebTestCase
{
    private function browser(bool $verified = true): KernelBrowser
    {
        putenv('DATABASE_URL=sqlite:///:memory:');
        $_ENV['DATABASE_URL'] = $_SERVER['DATABASE_URL'] = 'sqlite:///:memory:';
        $client = self::createClient([], ['HTTP_HOST' => 'gravestone.inventoryit.org']);
        $client->disableReboot();
        $em = self::getContainer()->get(EntityManagerInterface::class);
        (new SchemaTool($em))->createSchema($em->getMetadataFactory()->getAllMetadata());
        $user = (new User())->setEmail('Collector@Example.test')->setIsVerified($verified);
        $user->setPassword(self::getContainer()->get(UserPasswordHasherInterface::class)->hashPassword($user, 'test-password'));
        $em->persist($user); $em->flush();
        return $client;
    }

    public function testCapitalizedLoginKeepsGravestoneProfileAndRejectsOldPricingTarget(): void
    {
        $client = $this->browser();
        $crawler = $client->request('GET', '/login');
        self::assertSelectorNotExists('a[href="/lookup"]');
        self::assertSelectorNotExists('a[href="/inventory"]');
        $form = $crawler->selectButton('Sign in')->form(['_username'=>'COLLECTOR@example.TEST', '_password'=>'test-password']);
        $client->request('POST', '/login', $form->getPhpValues() + ['_target_path'=>'/capture?profile=garage_sale']);
        self::assertResponseRedirects('/sites/stone/app');
        $client->followRedirect();
        self::assertResponseIsSuccessful();
        self::assertSelectorExists('[data-controller="stone-capture"]');
        self::assertSelectorNotExists('[data-capture-target="profile"]');
        self::assertSelectorNotExists('[data-capture-target="price"]');
    }

    public function testOldUrlsAndConflictingProfileCannotSwitchGravestoneHost(): void
    {
        $client = $this->browser();
        foreach (['/capture?profile=garage_sale','/inventory/capture','/lookup','/sites/resale/app'] as $path) {
            $client->request('GET', $path);
            self::assertResponseRedirects('/sites/stone/app');
        }
        $client->request('POST', '/api/camera/capture', ['profile'=>'garage_sale']);
        self::assertResponseStatusCodeSame(409);
        $client->request('POST', '/stones/upload', server: ['HTTP_HOST'=>'book.inventoryit.org']);
        self::assertResponseStatusCodeSame(409);
    }

    public function testCaseInsensitiveLookupDoesNotBypassVerificationOrPassword(): void
    {
        $client = $this->browser(false);
        $crawler = $client->request('GET', '/login');
        $client->submit($crawler->selectButton('Sign in')->form(['_username'=>'collector@example.test','_password'=>'test-password']));
        self::assertResponseRedirects('/login');
        $client->request('GET', '/sites/stone/app');
        self::assertResponseRedirects('http://gravestone.inventoryit.org/login');
    }

    public function testPairingTargetSurvivesSignIn(): void
    {
        $client = $this->browser();
        $client->request('GET', '/stones/pair');
        $crawler = $client->followRedirect();
        $client->submit($crawler->selectButton('Sign in')->form(['_username'=>'collector@example.test','_password'=>'test-password']));
        self::assertResponseRedirects('http://gravestone.inventoryit.org/stones/pair');
    }
    public function testWrongPasswordStillFailsWithCapitalizedEmail(): void
    {
        $client = $this->browser();
        $crawler = $client->request('GET', '/login');
        $client->submit($crawler->selectButton('Sign in')->form(['_username'=>'COLLECTOR@example.test','_password'=>'wrong-password']));
        self::assertResponseRedirects('/login');
    }

    public function testAmbiguousLegacyEmailsAreNotSilentlySelected(): void
    {
        $this->browser();
        $em = self::getContainer()->get(EntityManagerInterface::class);
        $other = (new User())->setEmail('collector@example.test')->setPassword('unused')->setIsVerified(true);
        $em->persist($other); $em->flush();
        $this->expectException(\Symfony\Component\Security\Core\Exception\UserNotFoundException::class);
        $em->getRepository(User::class)->loadUserByIdentifier('COLLECTOR@example.test');
    }

}
